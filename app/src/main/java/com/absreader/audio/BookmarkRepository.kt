package com.absreader.audio

import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountDao
import com.absreader.data.db.BookmarkDao
import com.absreader.data.db.BookmarkEntity
import com.absreader.di.ApplicationScope
import com.absreader.sync.ProgressSyncScheduler
import com.absreader.sync.abs.AbsBookmark
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Brings the local bookmarks in step with the server's list. Pure, for tests. */
internal object BookmarkMerge {
    data class Result(val upserts: List<BookmarkEntity>, val deletes: List<BookmarkEntity>)

    /**
     * [remote] is the user's whole list from the server. Bookmarks changed here and not yet sent
     * are kept as they are; the rest follow the server: new ones are added, renamed ones renamed and
     * those deleted on another device deleted. A delete waiting to be sent whose bookmark is already
     * gone from the server is done.
     */
    fun merge(accountId: String, local: List<BookmarkEntity>, remote: List<AbsBookmark>): Result {
        val remoteByKey = remote.associateBy { it.libraryItemId to it.time }
        val localByKey = local.associateBy { it.itemId to it.time }
        val upserts = mutableListOf<BookmarkEntity>()
        val deletes = mutableListOf<BookmarkEntity>()
        for ((key, r) in remoteByKey) {
            val l = localByKey[key]
            when {
                l == null -> upserts += fromRemote(accountId, r)
                l.pending != null -> Unit
                l.title != r.title -> upserts += l.copy(title = r.title)
            }
        }
        for (l in local) {
            if ((l.itemId to l.time) in remoteByKey) continue
            when (l.pending) {
                null, BookmarkEntity.DELETE -> deletes += l
                // Added here (or renamed here after being deleted elsewhere): it goes to the server next.
                else -> Unit
            }
        }
        return Result(upserts, deletes)
    }

    fun fromRemote(accountId: String, r: AbsBookmark) = BookmarkEntity(
        accountId = accountId,
        itemId = r.libraryItemId,
        time = r.time,
        title = r.title,
        createdAt = r.createdAt,
        pending = null,
    )

    /** Bookmarks are made at a whole second, as the Audiobookshelf apps do, so their times stay exact. */
    fun bookmarkTime(positionSeconds: Double): Double = kotlin.math.floor(positionSeconds.coerceAtLeast(0.0))
}

/**
 * Audiobook bookmarks, kept here and on the server (Audiobookshelf keeps them on the user, with
 * `POST`, `PATCH` and `DELETE /api/me/item/:id/bookmark`). Changes are saved here first and sent
 * right away, or later by the sync worker when the server can't be reached, so bookmarks work
 * offline. The server's list arrives with `/api/me` and with the live socket's `user_updated`.
 */
@Singleton
class BookmarkRepository @Inject constructor(
    private val dao: BookmarkDao,
    private val accountDao: AccountDao,
    private val accounts: AccountRepository,
    private val scheduler: ProgressSyncScheduler,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val mutex = Mutex()
    /** One push at a time, so a delete can't overtake the add it undoes. */
    private val pushMutex = Mutex()

    fun observe(accountId: String, itemId: String): Flow<List<BookmarkEntity>> = dao.observe(accountId, itemId)

    /** Adds a bookmark at [positionSeconds] (rounded down to the second). */
    suspend fun add(accountId: String, itemId: String, positionSeconds: Double, title: String, now: Long = System.currentTimeMillis()) {
        val time = BookmarkMerge.bookmarkTime(positionSeconds)
        mutex.withLock {
            val old = dao.get(accountId, itemId, time)
            // One already there (or being deleted) keeps its place on the server: this renames it.
            val pending = when (old?.pending) {
                null -> if (old == null) BookmarkEntity.CREATE else BookmarkEntity.RENAME
                BookmarkEntity.CREATE -> BookmarkEntity.CREATE
                else -> BookmarkEntity.RENAME
            }
            dao.upsert(BookmarkEntity(accountId, itemId, time, title.ifBlank { DEFAULT_TITLE }, old?.createdAt ?: now, pending))
        }
        pushSoon()
    }

    suspend fun rename(bookmark: BookmarkEntity, title: String) {
        mutex.withLock {
            val current = dao.get(bookmark.accountId, bookmark.itemId, bookmark.time) ?: return
            val pending = if (current.pending == BookmarkEntity.CREATE) BookmarkEntity.CREATE else BookmarkEntity.RENAME
            dao.upsert(current.copy(title = title.ifBlank { current.title }, pending = pending))
        }
        pushSoon()
    }

    suspend fun delete(bookmark: BookmarkEntity) {
        mutex.withLock {
            val current = dao.get(bookmark.accountId, bookmark.itemId, bookmark.time) ?: return
            // Also one not confirmed as added: the server may have it all the same (being sent right
            // now, or the answer was lost), and would bring it back. Deleting one it lacks is fine.
            dao.upsert(current.copy(pending = BookmarkEntity.DELETE))
        }
        pushSoon()
    }

    /** Takes the server's whole list of the account's bookmarks. */
    suspend fun applyRemote(accountId: String, remote: List<AbsBookmark>) = mutex.withLock {
        val result = BookmarkMerge.merge(accountId, dao.getAll(accountId), remote)
        if (result.upserts.isNotEmpty() || result.deletes.isNotEmpty()) dao.apply(result.upserts, result.deletes)
    }

    /** Sends what changed here, then takes the server's list. For when the player opens a book. */
    suspend fun refresh(accountId: String, client: AbsClient) {
        runCatching { pushDirty() }
        val remote = try {
            client.bookmarks()
        } catch (e: CancellationException) {
            throw e
        } catch (_: AbsException) {
            return
        } ?: return
        applyRemote(accountId, remote)
    }

    /** Sends every bookmark changed here. Throws [AbsException.Network] (after trying all) when offline. */
    suspend fun pushDirty(): Unit = pushMutex.withLock {
        var networkError: AbsException.Network? = null
        for (row in dao.getPending()) {
            val account = accountDao.get(row.accountId) ?: continue
            val client = accounts.client(account)
            try {
                when (row.pending) {
                    BookmarkEntity.CREATE -> client.createBookmark(row.itemId, row.time, row.title)
                    BookmarkEntity.RENAME -> try {
                        client.renameBookmark(row.itemId, row.time, row.title)
                    } catch (_: AbsException.NotFound) {
                        // Deleted on another device meanwhile: the rename brings it back.
                        client.createBookmark(row.itemId, row.time, row.title)
                    }
                    BookmarkEntity.DELETE -> try {
                        client.deleteBookmark(row.itemId, row.time)
                    } catch (_: AbsException.NotFound) {
                        // Already gone.
                    }
                }
                settle(row)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AbsException.Network) {
                networkError = e
            } catch (_: AbsException.NotFound) {
                // The book is gone from the server: nothing to keep in step with.
                mutex.withLock { dao.delete(row.accountId, row.itemId, row.time) }
            } catch (_: AbsException) {
                // Signed out or a server error: left for the next push.
            }
        }
        networkError?.let { throw it }
    }

    /** Marks [sent] as in step with the server, unless it changed again while it was being sent. */
    private suspend fun settle(sent: BookmarkEntity) = mutex.withLock {
        val now = dao.get(sent.accountId, sent.itemId, sent.time) ?: return@withLock
        if (now != sent) return@withLock
        if (sent.pending == BookmarkEntity.DELETE) dao.delete(sent.accountId, sent.itemId, sent.time)
        else dao.upsert(sent.copy(pending = null))
    }

    private fun pushSoon() {
        scope.launch {
            try {
                pushDirty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                scheduler.schedulePush()
            }
        }
    }

    companion object {
        const val DEFAULT_TITLE = "Bookmark"
    }
}

package com.absreader.sync

import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountDao
import com.absreader.data.db.ProgressDao
import com.absreader.data.db.ProgressEntity
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.sync.abs.AbsProgressUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * All timestamps in the progress table are on the server's clock ([ServerClock]).
 *
 * Keeps local reading positions and Audiobookshelf in agreement. The newest change wins:
 * local edits are pushed, and a server copy that is newer than anything we have replaces ours.
 */
@Singleton
class ProgressRepository @Inject constructor(
    private val dao: ProgressDao,
    private val accountDao: AccountDao,
    private val accounts: AccountRepository,
    private val scheduler: ProgressSyncScheduler,
    private val trackerSync: com.absreader.trackers.TrackerSyncScheduler,
    private val clock: ServerClock,
) {
    private val mutex = Mutex()

    fun observe(accountId: String, itemId: String): Flow<ProgressEntity?> = dao.observe(accountId, itemId)

    fun observeAll(accountId: String): Flow<List<ProgressEntity>> = dao.observeAll(accountId)

    suspend fun get(accountId: String, itemId: String): ProgressEntity? = dao.get(accountId, itemId)

    /** Records a position change made on this device and schedules a push. */
    suspend fun saveLocal(
        accountId: String,
        itemId: String,
        locatorJson: String?,
        progress: Double,
        ebookLocation: String?,
        isFinished: Boolean? = null,
        /** On the server's clock (see [ServerClock]). */
        now: Long = clock.now(ClockOffsets.serverOf(accountId)),
    ) {
        mutex.withLock {
            val existing = dao.get(accountId, itemId)
            dao.upsert(
                ProgressEntity(
                    accountId = accountId,
                    itemId = itemId,
                    locatorJson = locatorJson,
                    progress = progress.coerceIn(0.0, 1.0),
                    ebookLocation = ebookLocation,
                    isFinished = isFinished ?: existing?.isFinished ?: false,
                    localUpdatedAt = now,
                    remoteUpdatedAt = existing?.remoteUpdatedAt ?: 0,
                    dirty = true,
                )
            )
        }
        scheduler.schedulePush()
        trackerSync.schedule()
    }

    suspend fun setFinished(accountId: String, itemId: String, finished: Boolean) {
        val existing = dao.get(accountId, itemId)
        saveLocal(
            accountId, itemId,
            locatorJson = existing?.locatorJson,
            progress = if (finished) 1.0 else existing?.progress ?: 0.0,
            ebookLocation = existing?.ebookLocation,
            isFinished = finished,
        )
    }

    /**
     * Hides the book from "Continue reading" here and on the server, keeping its position. Opening
     * it again (any position change) shows it again.
     */
    suspend fun hideFromContinueReading(
        accountId: String,
        itemId: String,
        now: Long = clock.now(ClockOffsets.serverOf(accountId)),
    ) {
        mutex.withLock {
            val existing = dao.get(accountId, itemId) ?: return
            if (existing.hidden) return
            dao.upsert(existing.copy(hidden = true, localUpdatedAt = now, dirty = true))
        }
        scheduler.schedulePush()
    }

    /**
     * Marks the book unread: forgets the position here and deletes the server's progress record,
     * so it's unread on every device. Works offline; the delete is sent with the next push.
     */
    suspend fun markUnread(
        accountId: String,
        itemId: String,
        now: Long = clock.now(ClockOffsets.serverOf(accountId)),
    ) {
        mutex.withLock {
            val existing = dao.get(accountId, itemId)
            dao.upsert(
                ProgressEntity(
                    accountId = accountId,
                    itemId = itemId,
                    locatorJson = null,
                    progress = 0.0,
                    ebookLocation = null,
                    isFinished = false,
                    localUpdatedAt = now,
                    remoteUpdatedAt = existing?.remoteUpdatedAt ?: 0,
                    dirty = true,
                    discardPending = true,
                )
            )
        }
        scheduler.schedulePush()
    }

    /** Merges one server progress record. Returns true if the local copy changed. */
    suspend fun applyRemote(accountId: String, remote: AbsMediaProgress): Boolean = mutex.withLock {
        applyLocked(accountId, remote, dao.get(accountId, remote.libraryItemId))
    }

    /**
     * Merges many records at once, e.g. the socket's `user_updated`, which carries the user's whole
     * progress list on every save from any device. Local rows are read in one query and records we
     * have already seen are skipped without touching the database. Returns the records that changed
     * the local copy.
     */
    suspend fun applyRemoteAll(accountId: String, remotes: List<AbsMediaProgress>): List<AbsMediaProgress> {
        if (remotes.isEmpty()) return emptyList()
        return mutex.withLock {
            val locals = dao.getAll(accountId).associateBy { it.itemId }
            remotes.filter { remote ->
                val local = locals[remote.libraryItemId]
                if (local != null && remote.lastUpdate <= local.remoteUpdatedAt) return@filter false
                applyLocked(accountId, remote, local)
            }
        }
    }

    private suspend fun applyLocked(accountId: String, remote: AbsMediaProgress, local: ProgressEntity?): Boolean {
        if (remote.episodeId != null) return false
        val hasEbookData = remote.ebookLocation != null || (remote.ebookProgress ?: 0.0) > 0.0 || remote.isFinished
        if (!hasEbookData) return false
        return when (ProgressMerge.decide(local, remote)) {
            ProgressMerge.Decision.KeepLocal -> false
            ProgressMerge.Decision.AcknowledgeOnly -> {
                // Same position, but the server may have hidden or unhidden it.
                dao.upsert(local!!.copy(remoteUpdatedAt = remote.lastUpdate, dirty = false, hidden = remote.hideFromContinueListening))
                false
            }
            ProgressMerge.Decision.TakeRemote -> {
                dao.upsert(
                    ProgressEntity(
                        accountId = accountId,
                        itemId = remote.libraryItemId,
                        locatorJson = null,
                        progress = (remote.ebookProgress ?: if (remote.isFinished) 1.0 else 0.0).coerceIn(0.0, 1.0),
                        ebookLocation = remote.ebookLocation,
                        isFinished = remote.isFinished,
                        hidden = remote.hideFromContinueListening,
                        localUpdatedAt = local?.localUpdatedAt ?: 0,
                        remoteUpdatedAt = remote.lastUpdate,
                        dirty = false,
                    )
                )
                trackerSync.schedule()
                true
            }
        }
    }

    /** Fetches the server's copy of one item. Network failures are swallowed (offline reading). */
    suspend fun pull(accountId: String, client: AbsClient, itemId: String): Boolean = try {
        client.progress(itemId)?.let { applyRemote(accountId, it) } ?: false
    } catch (_: AbsException) {
        false
    }

    /**
     * Fetches the user's whole progress list. Books whose server record is gone (marked unread
     * on another device, e.g. "Discard progress" in the ABS web app) are reset to unread here.
     */
    suspend fun pullAll(accountId: String, client: AbsClient) {
        val requestedAt = clock.now(ClockOffsets.serverOf(accountId))
        val all = client.me().mediaProgress
        applyRemoteAll(accountId, all)
        resetMissing(accountId, all, requestedAt)
    }

    /**
     * True if [all], a complete progress list (the socket's `user_updated`), lacks a book this
     * device knows the server had. The caller then runs [pullAll], which checks with a fresh
     * request: socket events can be older than our latest push.
     */
    suspend fun hasMissing(accountId: String, all: List<AbsMediaProgress>): Boolean {
        val ids = all.mapTo(HashSet()) { it.libraryItemId }
        return dao.getAll(accountId).any { ProgressMerge.wasOnServer(it) && it.itemId !in ids }
    }

    private suspend fun resetMissing(accountId: String, all: List<AbsMediaProgress>, requestedAtServerMs: Long) {
        val ids = all.mapTo(HashSet()) { it.libraryItemId }
        mutex.withLock {
            for (local in dao.getAll(accountId)) {
                if (local.itemId in ids || !ProgressMerge.missingMeansDeleted(local, requestedAtServerMs)) continue
                dao.upsert(
                    local.copy(locatorJson = null, progress = 0.0, ebookLocation = null, isFinished = false, hidden = false)
                )
            }
        }
    }

    /** Pushes every dirty row. Throws [AbsException.Network] so the worker can retry. */
    suspend fun pushDirty() {
        var networkError: AbsException.Network? = null
        for (row in dao.getDirty()) {
            val account = accountDao.get(row.accountId) ?: continue
            val client = accounts.client(account)
            try {
                if (row.discardPending) {
                    pushDiscard(row, client, account.serverUrl)
                    continue
                }
                val sentAt = System.currentTimeMillis()
                client.updateProgress(
                    row.itemId,
                    AbsProgressUpdate(row.ebookLocation, row.progress, row.isFinished, row.hidden),
                )
                dao.markPushed(
                    row.accountId, row.itemId, row.localUpdatedAt,
                    ProgressMerge.pushedRemoteUpdatedAt(clock.toServer(account.serverUrl, sentAt), row.remoteUpdatedAt),
                )
            } catch (e: AbsException.Network) {
                networkError = e
            } catch (_: AbsException.NotFound) {
                // Item removed from the server; nothing to sync to.
                if (row.discardPending) {
                    dao.markDiscarded(row.accountId, row.itemId, row.localUpdatedAt, row.remoteUpdatedAt)
                } else {
                    dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, row.remoteUpdatedAt)
                }
            } catch (_: AbsException) {
                // Signed out or a server error for this item: leave it dirty and push the rest.
            }
        }
        networkError?.let { throw it }
    }

    /**
     * Deletes the server's record for a book marked unread here. The delete takes the record's own
     * id, so it's looked up first. If the book was read on another device after it was marked
     * unread here, that newer position wins and nothing is deleted.
     */
    private suspend fun pushDiscard(row: ProgressEntity, client: AbsClient, serverUrl: String) {
        val sentAt = System.currentTimeMillis()
        val remote = client.progress(row.itemId)
        if (remote != null && remote.lastUpdate > row.localUpdatedAt) {
            applyRemote(row.accountId, remote)
            return
        }
        remote?.id?.let { client.deleteProgress(it) }
        dao.markDiscarded(
            row.accountId, row.itemId, row.localUpdatedAt,
            ProgressMerge.pushedRemoteUpdatedAt(clock.toServer(serverUrl, sentAt), row.remoteUpdatedAt),
        )
    }
}

/** Pure merge rules, kept separate so they can be unit tested. */
object ProgressMerge {
    enum class Decision { KeepLocal, TakeRemote, AcknowledgeOnly }

    /**
     * `remoteUpdatedAt` to store after a successful push sent at [sentAtServerMs] (device send time
     * on the server's clock). The server's `lastUpdate` for our write is at or after that moment, so
     * a value a little below it guarantees the server's echo is recognized (and acknowledged with
     * its exact time) while changes from other devices made after our push are never skipped.
     */
    fun pushedRemoteUpdatedAt(sentAtServerMs: Long, previousRemoteUpdatedAt: Long): Long =
        maxOf(previousRemoteUpdatedAt, sentAtServerMs - CLOCK_UNCERTAINTY_MS)

    /** `Date` headers have one-second resolution. */
    const val CLOCK_UNCERTAINTY_MS = 1_000L

    /** True if [local] holds a position the server has confirmed it had. */
    fun wasOnServer(local: ProgressEntity): Boolean =
        !local.dirty && !local.discardPending && local.remoteUpdatedAt > 0 && (local.progress > 0 || local.isFinished)

    /**
     * Whether [local]'s absence from a full progress list requested at [requestedAtServerMs] means
     * the server deleted it. A record we pushed just before the request may not be in the list
     * yet, so recent ones are kept.
     */
    fun missingMeansDeleted(local: ProgressEntity, requestedAtServerMs: Long): Boolean =
        wasOnServer(local) && local.remoteUpdatedAt + 2 * CLOCK_UNCERTAINTY_MS < requestedAtServerMs

    fun decide(local: ProgressEntity?, remote: AbsMediaProgress): Decision {
        if (local == null) return Decision.TakeRemote
        if (remote.lastUpdate <= local.remoteUpdatedAt) return Decision.KeepLocal
        if (local.dirty && local.localUpdatedAt >= remote.lastUpdate) return Decision.KeepLocal
        // The server echoes what we pushed: keep our precise locator.
        val same = remote.ebookLocation == local.ebookLocation &&
            abs((remote.ebookProgress ?: 0.0) - local.progress) < 0.0005 &&
            remote.isFinished == local.isFinished
        if (same) return if (local.dirty) Decision.KeepLocal else Decision.AcknowledgeOnly
        if (!local.dirty && local.localUpdatedAt >= remote.lastUpdate) return Decision.KeepLocal
        return Decision.TakeRemote
    }
}

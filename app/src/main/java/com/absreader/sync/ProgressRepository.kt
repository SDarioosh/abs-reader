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
import org.json.JSONObject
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
    /** Audiobook positions, which share the server's finished flag; null in tests without them. */
    private val listening: com.absreader.data.db.ListeningDao? = null,
) {
    private val mutex = Mutex()

    /**
     * What this device pushed lately, per `accountId|itemId`, so the server's late echo of an older
     * page isn't taken for another device's newer position (see [ProgressMerge.Decision.StaleEcho]).
     */
    private val pushLog = java.util.concurrent.ConcurrentHashMap<String, List<ProgressMerge.Pushed>>()

    private fun pushKey(accountId: String, itemId: String) = "$accountId|$itemId"

    private fun recordPush(row: ProgressEntity, sentAtServerMs: Long) {
        val pushed = ProgressMerge.Pushed(row.ebookLocation, row.progress, row.isFinished, sentAtServerMs)
        pushLog.compute(pushKey(row.accountId, row.itemId)) { _, old ->
            ProgressMerge.keepRecent(old.orEmpty() + pushed, now = sentAtServerMs)
        }
    }

    private fun recentPushes(accountId: String, itemId: String, now: Long): List<ProgressMerge.Pushed> =
        ProgressMerge.keepRecent(pushLog[pushKey(accountId, itemId)].orEmpty(), now)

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
        // The server has one finished flag for the ebook and the audiobook, and clearing it sends the
        // audiobook back to the start. Asked for here, so do the same: otherwise the push would leave
        // the flag alone for the audiobook's sake, and the book would come back finished.
        val audio = listening?.get(accountId, itemId)
        if (!finished && audio?.isFinished == true) {
            val now = clock.now(ClockOffsets.serverOf(accountId))
            listening.upsert(
                audio.copy(currentTime = 0.0, isFinished = false, localUpdatedAt = now, remoteUpdatedAt = now, dirty = false, serverTime = 0.0)
            )
        }
        saveLocal(
            accountId, itemId,
            locatorJson = existing?.locatorJson,
            progress = if (finished) 1.0 else existing?.let(::positionBeforeFinish) ?: 0.0,
            ebookLocation = existing?.ebookLocation,
            isFinished = finished,
        )
    }

    /**
     * How far [row] was read, for a book that's no longer finished: finishing it set its progress
     * to the end, but left the place itself alone. With no place at all, it was never opened.
     */
    private fun positionBeforeFinish(row: ProgressEntity): Double {
        if (!row.isFinished) return row.progress
        val place = row.locatorJson?.let { json ->
            runCatching { JSONObject(json).getJSONObject("locations").getDouble("totalProgression") }.getOrNull()
        }
        return place ?: if (row.locatorJson == null && row.ebookLocation == null) 0.0 else row.progress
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
     * so it's unread on every device. The record also holds the audiobook's position, so that goes
     * too. Works offline; the delete is sent with the next push.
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
        listening?.delete(accountId, itemId)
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
        val hasEbookPosition = remote.ebookLocation != null || (remote.ebookProgress ?: 0.0) > 0.0
        // The server keeps one finished flag for an item's ebook and audiobook. A finish on a record
        // with only a listening position is the audiobook's: the ebook stays as it is, so the two go
        // to Hardcover as separate reads.
        // So is a finish with the audiobook listened to the end and the ebook short of its end.
        val audiobookFinish = remote.isFinished && (
            (!hasEbookPosition && (remote.duration > 0 || remote.currentTime > 0)) ||
                (com.absreader.audio.ListeningMerge.listenedToEnd(remote) && (remote.ebookProgress ?: 0.0) < EBOOK_END)
            )
        val hasEbookData = hasEbookPosition || (remote.isFinished && !audiobookFinish)
        if (!hasEbookData) return false
        // The ebook's own finished state is ours when the flag is the audiobook's.
        val ebook = if (audiobookFinish) remote.copy(isFinished = local?.isFinished ?: false) else remote
        return applyEbook(accountId, ebook, local)
    }

    private suspend fun applyEbook(accountId: String, remote: AbsMediaProgress, local: ProgressEntity?): Boolean {
        val pushes = recentPushes(accountId, remote.libraryItemId, clock.now(ClockOffsets.serverOf(accountId)))
        return when (ProgressMerge.decide(local, remote, pushes)) {
            ProgressMerge.Decision.KeepLocal -> false
            ProgressMerge.Decision.StaleEcho -> {
                // The server holds a page this device has since left: keep ours, and push it again
                // so the server (and other devices) end on it too.
                dao.upsert(
                    local!!.copy(
                        localUpdatedAt = maxOf(local.localUpdatedAt, remote.lastUpdate + 1),
                        remoteUpdatedAt = remote.lastUpdate,
                        dirty = true,
                    )
                )
                scheduler.schedulePush()
                false
            }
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
     * Returns the list, which also holds audiobook positions (see `ListeningRepository`).
     */
    suspend fun pullAll(accountId: String, client: AbsClient): List<AbsMediaProgress> {
        val requestedAt = clock.now(ClockOffsets.serverOf(accountId))
        val all = client.me().mediaProgress
        applyRemoteAll(accountId, all)
        resetMissing(accountId, all, requestedAt)
        return all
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
                recordPush(row, clock.toServer(account.serverUrl, sentAt))
                // The server has one finished flag for the ebook and the audiobook, and clearing it
                // also sends the listening position back to 0: an unfinished ebook doesn't clear a
                // finish the audiobook set.
                val keepAudiobookFinish = !row.isFinished && listening?.get(row.accountId, row.itemId)?.isFinished == true
                client.updateProgress(
                    row.itemId,
                    AbsProgressUpdate(row.ebookLocation, row.progress, row.isFinished.takeUnless { keepAudiobookFinish }, row.hidden),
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

    private companion object {
        /** An ebook this far in is at its end. */
        const val EBOOK_END = 0.99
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
    enum class Decision {
        KeepLocal,
        TakeRemote,
        AcknowledgeOnly,

        /**
         * The server's copy is one this device pushed and has since moved on from, e.g. the page
         * before a few quick turns back: a push of it reached the server after the next page turn
         * was saved here, so it looks newer. Keep the local position and push it again.
         */
        StaleEcho,
    }

    /** A position this device pushed, sent at [sentAtServerMs] (on the server's clock). */
    data class Pushed(val ebookLocation: String?, val progress: Double, val isFinished: Boolean, val sentAtServerMs: Long)

    /** How long a push is remembered: its echo arrives within seconds, but a push can be slow. */
    const val PUSH_MEMORY_MS = 2 * 60_000L

    fun keepRecent(pushes: List<Pushed>, now: Long): List<Pushed> =
        pushes.filter { now - it.sentAtServerMs <= PUSH_MEMORY_MS }.takeLast(MAX_REMEMBERED_PUSHES)

    private const val MAX_REMEMBERED_PUSHES = 20

    private fun samePosition(remote: AbsMediaProgress, ebookLocation: String?, progress: Double, isFinished: Boolean) =
        remote.ebookLocation == ebookLocation &&
            abs((remote.ebookProgress ?: 0.0) - progress) < 0.0005 &&
            remote.isFinished == isFinished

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

    /** [ownPushes]: positions this device pushed lately, to recognize the server echoing an old one. */
    fun decide(local: ProgressEntity?, remote: AbsMediaProgress, ownPushes: List<Pushed> = emptyList()): Decision {
        if (local == null) return Decision.TakeRemote
        if (remote.lastUpdate <= local.remoteUpdatedAt) return Decision.KeepLocal
        if (local.dirty && local.localUpdatedAt >= remote.lastUpdate) return Decision.KeepLocal
        // The server echoes what we pushed: keep our precise locator.
        val same = samePosition(remote, local.ebookLocation, local.progress, local.isFinished)
        if (same) return if (local.dirty) Decision.KeepLocal else Decision.AcknowledgeOnly
        // Our own older push, landing on the server after we moved on. The server stamps a record
        // when it gets it, never earlier than we sent it.
        val ownEcho = ownPushes.any {
            it.sentAtServerMs <= remote.lastUpdate + CLOCK_UNCERTAINTY_MS &&
                samePosition(remote, it.ebookLocation, it.progress, it.isFinished)
        }
        if (ownEcho) return Decision.StaleEcho
        if (!local.dirty && local.localUpdatedAt >= remote.lastUpdate) return Decision.KeepLocal
        return Decision.TakeRemote
    }
}

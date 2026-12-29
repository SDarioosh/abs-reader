package com.absreader.audio

import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountDao
import com.absreader.data.db.ListeningDao
import com.absreader.data.db.ListeningEntity
import com.absreader.data.db.ListeningWithBook
import com.absreader.sync.ClockOffsets
import com.absreader.sync.ProgressSyncScheduler
import com.absreader.sync.ProgressMerge
import com.absreader.sync.ServerClock
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsListeningUpdate
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.trackers.TrackerSyncScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** An audiobook position that another device saved and that replaced the one here. */
data class RemoteListeningChange(val accountId: String, val itemId: String, val currentTime: Double, val finished: Boolean)

/** Decides between this device's audiobook position and the server's. Pure, for tests. */
internal object ListeningMerge {
    /** True when [remote] carries an audiobook position at all (ebook-only records don't). */
    fun hasListening(remote: AbsMediaProgress): Boolean = remote.episodeId == null && (remote.duration > 0 || remote.currentTime > 0)

    /**
     * Whether the server's record means the audiobook is finished. The server has one finished flag
     * for the ebook and the audiobook, so a finish only counts for listening when the position is
     * at the end (within a minute); otherwise it was the ebook that was finished.
     */
    fun finished(remote: AbsMediaProgress): Boolean =
        remote.isFinished && (remote.duration <= 0 || remote.currentTime >= remote.duration - FINISH_WINDOW_SECONDS)

    const val FINISH_WINDOW_SECONDS = 60.0

    /** Whether [remote]'s listening position is at the end of the audiobook (within [FINISH_WINDOW_SECONDS]). */
    fun listenedToEnd(remote: AbsMediaProgress): Boolean =
        remote.episodeId == null && remote.duration > 0 && remote.currentTime >= remote.duration - FINISH_WINDOW_SECONDS

    /**
     * Whether a playback session starting at [sessionTime] may have been restarted from 0 because
     * the item is finished on the server, so the record is worth reading ([resumeAt]).
     */
    fun mayHaveRestarted(sessionTime: Double, local: ListeningEntity?): Boolean =
        sessionTime <= 0.0 && !hasUnsentPosition(local)

    /**
     * Where to start playing: a position saved here and not yet sent (listened offline) is newer
     * than the server's. The server starts a finished item from 0; when that finish is the ebook's
     * (the listening position in [remote], the server's record, isn't at the end), start there.
     */
    fun resumeAt(sessionTime: Double, remote: AbsMediaProgress?, local: ListeningEntity?): Double {
        if (hasUnsentPosition(local)) return local!!.currentTime
        if (sessionTime > 0.0 || remote == null) return sessionTime
        return if (remote.isFinished && hasListening(remote) && !finished(remote)) remote.currentTime else sessionTime
    }

    private fun hasUnsentPosition(local: ListeningEntity?): Boolean = local != null && local.dirty && !local.isFinished

    /**
     * Whether the server's copy should replace [local]: it's newer than what we last saw and than
     * our unsent change, and its listening position moved. The record's time also changes when the
     * ebook is read, which says nothing about listening.
     */
    fun takeRemote(local: ListeningEntity?, remote: AbsMediaProgress): Boolean {
        if (!hasListening(remote)) return false
        if (local == null) return true
        if (remote.lastUpdate <= local.remoteUpdatedAt) return false
        if (!local.dirty) return !samePosition(remote.currentTime, local.currentTime) || finished(remote) != local.isFinished
        if (local.localUpdatedAt >= remote.lastUpdate) return false
        return local.serverTime == null || !samePosition(remote.currentTime, local.serverTime)
    }

    /** Positions this close (seconds) are the same: the server may round them. */
    fun samePosition(a: Double, b: Double): Boolean = kotlin.math.abs(a - b) < 1.0
}

/**
 * Audiobook positions, apart from ebook positions (Audiobookshelf keeps both on one record).
 * While a playback session is open the session sync saves the position on the server; this keeps
 * the local copy, and sends positions saved without a session (offline, or a session the server
 * dropped) with `PATCH /api/me/progress`. Timestamps are on the server's clock ([ServerClock]).
 */
@Singleton
class ListeningRepository @Inject constructor(
    private val dao: ListeningDao,
    private val accountDao: AccountDao,
    private val accounts: AccountRepository,
    private val scheduler: ProgressSyncScheduler,
    private val trackerSync: TrackerSyncScheduler,
    private val clock: ServerClock,
) {
    private val mutex = Mutex()

    /** The book this device is playing right now (account id to item id), whose position the server doesn't overwrite. */
    @Volatile private var playing: Pair<String, String>? = null

    private val _remoteChanges = MutableSharedFlow<RemoteListeningChange>(extraBufferCapacity = 16)
    /** Positions the server's copy replaced here, e.g. so a paused player can move to where another device left off. */
    val remoteChanges: SharedFlow<RemoteListeningChange> = _remoteChanges

    /**
     * Called by the player: while [itemId] plays here, positions from other devices (or the echo of
     * this device's own syncs) don't replace it; the player's next save wins. Its saves don't start
     * tracker syncs either until it stops. Null when nothing plays.
     */
    fun setPlaying(accountId: String, itemId: String?) {
        playing = itemId?.let { accountId to it }
    }

    /** Whether this device is playing [itemId] now; stalls to buffer or for a call still count. */
    private fun isPlaying(accountId: String, itemId: String) = playing == (accountId to itemId)

    fun observe(accountId: String, itemId: String): Flow<ListeningEntity?> = dao.observe(accountId, itemId)

    suspend fun get(accountId: String, itemId: String): ListeningEntity? = dao.get(accountId, itemId)

    /**
     * Records the position. [onServer] is true when a session sync just saved it there, so nothing
     * is left to push; otherwise a push is scheduled. Saves made while the book plays don't start a
     * Hardcover sync; the one made when it's paused, closed or finished does, shortly after.
     */
    suspend fun save(accountId: String, itemId: String, currentTime: Double, duration: Double, finished: Boolean, onServer: Boolean) {
        // A save that lands after the account signed out would leave a row that its next sign-in
        // pushes over the server's newer position.
        if (accountDao.get(accountId) == null) return
        mutex.withLock {
            val now = clock.now(ClockOffsets.serverOf(accountId))
            val old = dao.get(accountId, itemId)
            dao.upsert(
                ListeningEntity(
                    accountId = accountId,
                    itemId = itemId,
                    currentTime = currentTime,
                    duration = duration,
                    isFinished = finished,
                    localUpdatedAt = now,
                    remoteUpdatedAt = if (onServer) now else old?.remoteUpdatedAt ?: 0L,
                    dirty = !onServer,
                    serverTime = if (onServer) currentTime else old?.serverTime,
                )
            )
        }
        if (!onServer) scheduler.schedulePush()
        if (!isPlaying(accountId, itemId)) trackerSync.schedule(delaySeconds = TRACKER_DELAY_SECONDS)
    }

    /** Takes the server's position when it's newer. Returns true if it replaced ours. */
    suspend fun applyRemote(accountId: String, remote: AbsMediaProgress): Boolean = mutex.withLock {
        applyLocked(accountId, remote, dao.get(accountId, remote.libraryItemId))
    }

    private suspend fun applyLocked(accountId: String, remote: AbsMediaProgress, local: ListeningEntity?): Boolean {
        if (isPlaying(accountId, remote.libraryItemId)) return false
        if (!ListeningMerge.takeRemote(local, remote)) {
            // The same position, but the server may have hidden or unhidden the book.
            if (local != null && !local.dirty && remote.lastUpdate > local.remoteUpdatedAt && remote.hideFromContinueListening != local.hidden) {
                dao.upsert(local.copy(hidden = remote.hideFromContinueListening))
            }
            return false
        }
        val entity = remoteEntity(accountId, remote, local)
        dao.upsert(entity)
        _remoteChanges.tryEmit(RemoteListeningChange(accountId, entity.itemId, entity.currentTime, entity.isFinished))
        return true
    }

    /**
     * Asks the server for the book's position and takes it if someone listened further elsewhere
     * since. Returns the position to go by when it replaced ours, else null. Throws when the server
     * can't be reached.
     */
    suspend fun refresh(accountId: String, client: AbsClient, itemId: String): ListeningEntity? {
        val remote = client.progress(itemId) ?: return null
        return if (applyRemote(accountId, remote)) dao.get(accountId, itemId) else null
    }

    /**
     * Fetches the user's whole progress list with [load] and merges it. Audiobooks whose record is
     * gone from the server (their progress was discarded on another device) are forgotten here too.
     */
    suspend fun syncAll(accountId: String, load: suspend () -> List<AbsMediaProgress>): List<AbsMediaProgress> {
        val requestedAt = clock.now(ClockOffsets.serverOf(accountId))
        val all = load()
        applyRemoteAll(accountId, all)
        val ids = all.mapTo(HashSet()) { it.libraryItemId }
        mutex.withLock {
            for (local in dao.getAll(accountId)) {
                // One saved just before the request may not be in the list yet.
                val settled = !local.dirty && local.remoteUpdatedAt > 0 &&
                    local.remoteUpdatedAt + 2 * ProgressMerge.CLOCK_UNCERTAINTY_MS < requestedAt
                if (settled && local.itemId !in ids && !isPlaying(accountId, local.itemId)) dao.delete(accountId, local.itemId)
            }
        }
        return all
    }

    /**
     * Merges the user's whole progress list (or a socket batch), so audiobooks listened to on other
     * devices show under "Continue listening". Returns the item ids whose position changed here.
     */
    suspend fun applyRemoteAll(accountId: String, remotes: List<AbsMediaProgress>): List<String> {
        if (remotes.isEmpty()) return emptyList()
        return mutex.withLock {
            val locals = dao.getAll(accountId).associateBy { it.itemId }
            remotes.filter { applyLocked(accountId, it, locals[it.libraryItemId]) }.map { it.libraryItemId }
        }
    }

    private fun remoteEntity(accountId: String, remote: AbsMediaProgress, local: ListeningEntity?) = ListeningEntity(
        accountId = accountId,
        itemId = remote.libraryItemId,
        currentTime = remote.currentTime,
        duration = remote.duration.takeIf { it > 0 } ?: local?.duration ?: 0.0,
        isFinished = ListeningMerge.finished(remote),
        localUpdatedAt = remote.lastUpdate,
        remoteUpdatedAt = remote.lastUpdate,
        dirty = false,
        serverTime = remote.currentTime,
        hidden = remote.hideFromContinueListening,
    )

    /** Audiobooks started and not finished, newest first (see [ContinueListening]). */
    fun observeContinueListening(accountId: String, limit: Int = ContinueListening.LIMIT): Flow<List<ListeningWithBook>> =
        dao.observeInProgress(accountId).map { ContinueListening.order(it, limit) }

    /**
     * Sends every position saved without a session, unless someone listened elsewhere after it was
     * saved: then the server's position is taken instead. Throws [AbsException.Network] (after trying
     * all) when offline.
     */
    suspend fun pushDirty() {
        var networkError: AbsException.Network? = null
        for (row in dao.getDirty()) {
            val account = accountDao.get(row.accountId) ?: continue
            val client = accounts.client(account)
            try {
                if (refresh(row.accountId, client, row.itemId) != null) continue
                val sentAt = clock.now(account.serverUrl)
                client.updateListening(row.itemId, AbsListeningUpdate(row.currentTime, row.duration, row.progress, isFinished = true.takeIf { row.isFinished }))
                dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, sentAt)
            } catch (e: AbsException.Network) {
                networkError = e
            } catch (_: AbsException.NotFound) {
                // Removed from the server: nothing to sync to.
                dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, row.remoteUpdatedAt)
            } catch (_: AbsException) {
                // Signed out or a server error: leave it for the next push.
            }
        }
        networkError?.let { throw it }
    }

    private companion object {
        /** How long after a pause Hardcover hears about it, so pressing pause twice sends one update. */
        const val TRACKER_DELAY_SECONDS = 10L
    }
}

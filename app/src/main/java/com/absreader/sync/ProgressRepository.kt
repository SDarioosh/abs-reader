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
                dao.upsert(local!!.copy(remoteUpdatedAt = remote.lastUpdate, dirty = false))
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

    suspend fun pullAll(accountId: String, client: AbsClient) {
        applyRemoteAll(accountId, client.me().mediaProgress)
    }

    /** Pushes every dirty row. Throws [AbsException.Network] so the worker can retry. */
    suspend fun pushDirty() {
        var networkError: AbsException.Network? = null
        for (row in dao.getDirty()) {
            val account = accountDao.get(row.accountId) ?: continue
            val client = accounts.client(account)
            val sentAt = System.currentTimeMillis()
            try {
                client.updateProgress(
                    row.itemId,
                    AbsProgressUpdate(row.ebookLocation, row.progress, row.isFinished),
                )
                dao.markPushed(
                    row.accountId, row.itemId, row.localUpdatedAt,
                    ProgressMerge.pushedRemoteUpdatedAt(clock.toServer(account.serverUrl, sentAt), row.remoteUpdatedAt),
                )
            } catch (e: AbsException.Network) {
                networkError = e
            } catch (_: AbsException.NotFound) {
                // Item removed from the server; nothing to sync to.
                dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, row.remoteUpdatedAt)
            } catch (_: AbsException) {
                // Signed out or a server error for this item: leave it dirty and push the rest.
            }
        }
        networkError?.let { throw it }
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

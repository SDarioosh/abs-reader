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
        now: Long = System.currentTimeMillis(),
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
        if (remote.episodeId != null) return false
        val hasEbookData = remote.ebookLocation != null || (remote.ebookProgress ?: 0.0) > 0.0 || remote.isFinished
        if (!hasEbookData) return false
        val local = dao.get(accountId, remote.libraryItemId)
        val decision = ProgressMerge.decide(local, remote)
        when (decision) {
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
        client.me().mediaProgress.forEach { applyRemote(accountId, it) }
    }

    /** Pushes every dirty row. Throws [AbsException.Network] so the worker can retry. */
    suspend fun pushDirty() {
        var networkError: AbsException.Network? = null
        for (row in dao.getDirty()) {
            val account = accountDao.get(row.accountId) ?: continue
            val client = accounts.client(account)
            try {
                client.updateProgress(
                    row.itemId,
                    AbsProgressUpdate(row.ebookLocation, row.progress, row.isFinished),
                )
                dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, System.currentTimeMillis())
            } catch (e: AbsException.Network) {
                networkError = e
            } catch (_: AbsException.NotFound) {
                // Item removed from the server; nothing to sync to.
                dao.markPushed(row.accountId, row.itemId, row.localUpdatedAt, row.remoteUpdatedAt)
            }
        }
        networkError?.let { throw it }
    }
}

/** Pure merge rules, kept separate so they can be unit tested. */
object ProgressMerge {
    enum class Decision { KeepLocal, TakeRemote, AcknowledgeOnly }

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

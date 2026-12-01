package com.absreader.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.absreader.data.BookRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

sealed interface DownloadState {
    data object Idle : DownloadState
    data object Queued : DownloadState
    /** [percent] is -1 when the server didn't send a size. */
    data class Running(val percent: Int) : DownloadState
    data class Failed(val message: String) : DownloadState
}

@Singleton
class Downloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val books: BookRepository,
) {
    private val workManager get() = WorkManager.getInstance(context)

    fun enqueue(accountId: String, itemId: String) {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_ACCOUNT to accountId, DownloadWorker.KEY_ITEM to itemId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag(accountTag(accountId))
            .build()
        workManager.enqueueUniqueWork(name(accountId, itemId), ExistingWorkPolicy.KEEP, request)
    }

    fun cancel(accountId: String, itemId: String) {
        workManager.cancelUniqueWork(name(accountId, itemId))
    }

    /** Cancels every queued or running download of an account (e.g. when signing out). */
    fun cancelAll(accountId: String) {
        workManager.cancelAllWorkByTag(accountTag(accountId))
    }

    suspend fun delete(accountId: String, itemId: String) {
        cancel(accountId, itemId)
        books.deleteDownload(accountId, itemId)
    }

    fun observe(accountId: String, itemId: String): Flow<DownloadState> =
        workManager.getWorkInfosForUniqueWorkFlow(name(accountId, itemId)).map { infos ->
            val info = infos.lastOrNull() ?: return@map DownloadState.Idle
            when (info.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> DownloadState.Queued
                WorkInfo.State.RUNNING -> DownloadState.Running(info.progress.getInt(DownloadWorker.KEY_PROGRESS, -1))
                WorkInfo.State.FAILED ->
                    DownloadState.Failed(info.outputData.getString(DownloadWorker.KEY_ERROR) ?: "Download failed.")
                WorkInfo.State.SUCCEEDED, WorkInfo.State.CANCELLED -> DownloadState.Idle
            }
        }

    private fun name(accountId: String, itemId: String) = "download|$accountId|$itemId"

    private fun accountTag(accountId: String) = "download-account|$accountId"

    private companion object {
        const val TAG = "download"
    }
}

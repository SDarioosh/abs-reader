package com.absreader.trackers

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TrackerSyncScheduler @Inject constructor(@ApplicationContext private val context: Context) {
    /** Debounced: a reading session collapses into one update per minute at most. */
    fun schedule(delaySeconds: Long = 60, force: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<TrackerSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            .setInputData(workDataOf(TrackerSyncWorker.KEY_FORCE to force))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Runs another sync [delaySeconds] after the current one ends, without cancelling it (unlike
     * [schedule], which replaces a running sync). For work left over from a full batch.
     */
    fun scheduleFollowUp(delaySeconds: Long) {
        val request = OneTimeWorkRequestBuilder<TrackerSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    private companion object {
        const val NAME = "tracker-sync"
    }
}

@HiltWorker
class TrackerSyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val trackers: TrackerRepository,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val retry = trackers.pushAll(force = inputData.getBoolean(KEY_FORCE, false))
        return if (retry && runAttemptCount < 5) Result.retry() else Result.success()
    }

    companion object {
        const val KEY_FORCE = "force"
    }
}

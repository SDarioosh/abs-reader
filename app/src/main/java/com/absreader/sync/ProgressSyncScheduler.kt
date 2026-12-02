package com.absreader.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProgressSyncScheduler @Inject constructor(@ApplicationContext private val context: Context) {
    private val workManager get() = WorkManager.getInstance(context)
    private val networked = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Debounced push: page turns within a few seconds collapse into one request. */
    fun schedulePush(delaySeconds: Long = 3) {
        val request = OneTimeWorkRequestBuilder<ProgressSyncWorker>()
            .setConstraints(networked)
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        workManager.enqueueUniqueWork(PUSH, ExistingWorkPolicy.REPLACE, request)
    }

    fun syncNow() {
        val request = OneTimeWorkRequestBuilder<ProgressSyncWorker>()
            .setConstraints(networked)
            .setInputData(workDataOf(ProgressSyncWorker.KEY_PULL to true))
            .build()
        workManager.enqueueUniqueWork(FULL, ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Background pull every 6 hours, mainly to keep the widget current with other devices. Opening
     * the app syncs right away and page turns push on their own, so this can be rare. Each run
     * usually needs a token refresh (ABS access tokens last an hour), and refreshing in Android's
     * short background windows is the riskiest moment for the session, so fewer runs is safer.
     */
    fun schedulePeriodic() {
        val request = PeriodicWorkRequestBuilder<ProgressSyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(networked)
            .setInputData(workDataOf(ProgressSyncWorker.KEY_PULL to true))
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private companion object {
        const val PUSH = "progress-push"
        const val FULL = "progress-full-sync"
        const val PERIODIC = "progress-periodic"
    }
}

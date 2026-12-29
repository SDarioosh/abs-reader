package com.absreader

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.absreader.data.AccountRepository
import com.absreader.sync.ProgressSyncScheduler
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class AbsReaderApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var syncScheduler: ProgressSyncScheduler
    @Inject lateinit var liveSync: com.absreader.sync.LiveSyncManager
    @Inject lateinit var trackers: com.absreader.trackers.TrackerRepository
    @Inject @com.absreader.di.ApplicationScope lateinit var appScope: kotlinx.coroutines.CoroutineScope
    @Inject lateinit var cast: com.absreader.cast.CastBridge

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        syncScheduler.schedulePeriodic()
        liveSync.start()
        appScope.launch { runCatching { trackers.removeRetiredTrackers() } }
        // Google Cast, in the build that has it; must start on the main thread before the Cast button shows.
        cast.initialize()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // Covers come from the ABS server: they need the user's token and the account's connection settings.
        val callFactory = okhttp3.Call.Factory { request ->
            val auth = accounts.currentAuth
            val authed = if (auth != null && com.absreader.net.isOnServer(request.url, auth.serverUrl)) {
                request.newBuilder().header("Authorization", "Bearer ${auth.accessToken}").build()
            } else {
                request
            }
            accounts.activeOkHttp().newCall(authed)
        }
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { callFactory })) }
            .crossfade(true)
            .build()
    }
}

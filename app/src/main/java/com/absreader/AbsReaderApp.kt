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
import javax.inject.Inject

@HiltAndroidApp
class AbsReaderApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var syncScheduler: ProgressSyncScheduler
    @Inject lateinit var liveSync: com.absreader.sync.LiveSyncManager

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        syncScheduler.schedulePeriodic()
        liveSync.start()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // Covers come from the ABS server and may need the user's token.
        // Covers come from the ABS server: they need the user's token and the account's connection settings.
        val callFactory = okhttp3.Call.Factory { request ->
            val auth = accounts.currentAuth
            val authed = if (auth != null && request.url.toString().startsWith(auth.serverUrl)) {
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

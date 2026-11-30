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
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltAndroidApp
class AbsReaderApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var okHttp: OkHttpClient
    @Inject lateinit var accounts: AccountRepository
    @Inject lateinit var syncScheduler: ProgressSyncScheduler

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        syncScheduler.schedulePeriodic()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        // Covers come from the ABS server and may need the user's token.
        val client = okHttp.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val auth = accounts.currentAuth
            if (auth != null && request.url.toString().startsWith(auth.serverUrl)) {
                chain.proceed(request.newBuilder().header("Authorization", "Bearer ${auth.accessToken}").build())
            } else {
                chain.proceed(request)
            }
        }.build()
        return ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }
            .crossfade(true)
            .build()
    }
}

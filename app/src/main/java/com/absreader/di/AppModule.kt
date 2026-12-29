package com.absreader.di

import android.content.Context
import androidx.room.Room
import com.absreader.BuildConfig
import com.absreader.data.db.AccountDao
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.BookDao
import com.absreader.data.db.ProgressDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    fun json(): Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = true
    }

    @Provides
    @Singleton
    @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides
    @Singleton
    fun okHttp(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Provides
    @Singleton
    fun httpClient(okHttp: OkHttpClient, json: Json): HttpClient = buildHttpClient(okHttp, json)

    /** Shared Ktor setup; per-server clients use the same settings over their own OkHttp client. */
    fun buildHttpClient(okHttp: OkHttpClient, json: Json): HttpClient = HttpClient(OkHttp) {
        engine { preconfigured = okHttp }
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 30_000
        }
        defaultRequest { header(HttpHeaders.UserAgent, USER_AGENT) }
        expectSuccess = false
    }

    val USER_AGENT = "ABSReader/${BuildConfig.VERSION_NAME} (Android)"

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "abs-reader.db").build()

    @Provides fun accountDao(db: AppDatabase): AccountDao = db.accountDao()
    @Provides fun bookDao(db: AppDatabase): BookDao = db.bookDao()
    @Provides fun progressDao(db: AppDatabase): ProgressDao = db.progressDao()
    @Provides fun annotationDao(db: AppDatabase): com.absreader.data.db.AnnotationDao = db.annotationDao()
    @Provides fun trackerLinkDao(db: AppDatabase): com.absreader.data.db.TrackerLinkDao = db.trackerLinkDao()
    @Provides fun readingSessionDao(db: AppDatabase): com.absreader.data.db.ReadingSessionDao = db.readingSessionDao()
    @Provides fun listeningDao(db: AppDatabase): com.absreader.data.db.ListeningDao = db.listeningDao()
    @Provides fun audioDownloadDao(db: AppDatabase): com.absreader.data.db.AudioDownloadDao = db.audioDownloadDao()
    @Provides fun bookmarkDao(db: AppDatabase): com.absreader.data.db.BookmarkDao = db.bookmarkDao()
}

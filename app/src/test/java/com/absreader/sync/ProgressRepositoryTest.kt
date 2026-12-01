package com.absreader.sync

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.absreader.data.AccountRepository
import com.absreader.data.db.AccountEntity
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.ProgressEntity
import com.absreader.data.prefs.SettingsRepository
import com.absreader.data.secure.TokenCipher
import com.absreader.net.CertificateProbe
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.trackers.TrackerSyncScheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProgressRepositoryTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var db: AppDatabase
    private lateinit var repo: ProgressRepository
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { k -> TokenCipher { k } }
    /** Status the fake server answers for each account's progress PATCH. */
    private val statusFor = mutableMapOf<String, HttpStatusCode>()
    private val patched = mutableListOf<String>()

    @Before fun setUp() {
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, Configuration.Builder().setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor()).build())
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val http = HttpClient(MockEngine { request ->
            val host = request.url.host
            patched += "$host ${request.url.encodedPath}"
            respond("OK", statusFor[host] ?: HttpStatusCode.OK)
        }) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
        val accounts = AccountRepository(
            db.accountDao(), db.bookDao(), SettingsRepository(context, json), cipher, http, OkHttpClient(), json,
            CertificateProbe(OkHttpClient()), ServerClock(context), scope,
        )
        repo = ProgressRepository(
            db.progressDao(), db.accountDao(), accounts, ProgressSyncScheduler(context), TrackerSyncScheduler(context), ServerClock(context),
        )
    }

    @After fun tearDown() {
        db.close()
        scope.cancel()
    }

    private suspend fun account(host: String): String {
        val id = "https://$host|u"
        db.accountDao().upsert(AccountEntity(id, "https://$host", "u", "u", cipher.encrypt("t"), null, null, null, 0))
        return id
    }

    private fun row(account: String, item: String, progress: Double, remoteAt: Long = 0, dirty: Boolean = false) =
        ProgressEntity(account, item, null, progress, "epubcfi(/6/4!/4)", false, 1_000, remoteAt, dirty)

    @Test fun `a batch skips records already seen and reports only real changes`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "seen", 0.1, remoteAt = 5_000))
        db.progressDao().upsert(row(a, "older", 0.2, remoteAt = 1_000))
        val changed = repo.applyRemoteAll(
            a,
            listOf(
                AbsMediaProgress(libraryItemId = "seen", ebookProgress = 0.9, lastUpdate = 5_000),
                AbsMediaProgress(libraryItemId = "older", ebookProgress = 0.7, ebookLocation = "epubcfi(/6/8!/4)", lastUpdate = 9_000),
                AbsMediaProgress(libraryItemId = "new", ebookProgress = 0.4, lastUpdate = 9_000),
                AbsMediaProgress(libraryItemId = "audio", progress = 0.5, lastUpdate = 9_000),
            ),
        )
        assertEquals(listOf("older", "new"), changed.map { it.libraryItemId })
        assertEquals(0.1, db.progressDao().get(a, "seen")!!.progress, 0.0)
        assertEquals(0.7, db.progressDao().get(a, "older")!!.progress, 0.0)
        assertEquals(null, db.progressDao().get(a, "audio"))
    }

    @Test fun `one account's expired session doesn't stop other accounts from syncing`() = runTest {
        val expired = account("expired.test")
        val fine = account("fine.test")
        statusFor["expired.test"] = HttpStatusCode.Unauthorized
        db.progressDao().upsert(row(expired, "a", 0.3, dirty = true))
        db.progressDao().upsert(row(fine, "b", 0.4, dirty = true))
        repo.pushDirty()
        assertTrue(db.progressDao().get(expired, "a")!!.dirty)
        assertFalse(db.progressDao().get(fine, "b")!!.dirty)
    }

    @Test fun `a push doesn't mark clean a row the server replaced meanwhile`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.3, dirty = true))
        // A newer remote copy arrives (dirty -> false) while a push of the old row is in flight.
        repo.applyRemote(a, AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.8, ebookLocation = "epubcfi(/6/9!/4)", lastUpdate = 99_000))
        db.progressDao().markPushed(a, "x", pushedLocalUpdatedAt = 1_000, remoteUpdatedAt = 50_000)
        assertEquals(99_000, db.progressDao().get(a, "x")!!.remoteUpdatedAt)
    }
}

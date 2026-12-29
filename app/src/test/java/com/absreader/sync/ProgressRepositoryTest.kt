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
import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsMediaProgress
import com.absreader.sync.abs.AbsTokenStore
import com.absreader.trackers.TrackerSyncScheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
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
    private lateinit var listening: com.absreader.audio.ListeningRepository
    private lateinit var http: HttpClient

    private object StaticTokens : AbsTokenStore {
        override suspend fun accessToken() = "t"
        override suspend fun refreshToken() = null
        override suspend fun updateTokens(accessToken: String, refreshToken: String?) = Unit
    }
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { k -> TokenCipher { k } }
    /** Status the fake server answers for each account's progress PATCH. */
    private val statusFor = mutableMapOf<String, HttpStatusCode>()
    /** Requests the fake server got, as `METHOD host path`, and the bodies of PATCHes. */
    private val requests = mutableListOf<String>()
    private val patchBodies = mutableListOf<String>()
    /** JSON the fake server answers for a `METHOD path`; anything else gets "OK". */
    private val answers = mutableMapOf<String, String>()
    /** Runs while the fake server handles a progress PATCH, e.g. to turn a page mid-push. */
    private var duringPatch: (suspend () -> Unit)? = null

    @Before fun setUp() {
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, Configuration.Builder().setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor()).build())
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        http = HttpClient(MockEngine { request ->
            val host = request.url.host
            val key = "${request.method.value} ${request.url.encodedPath}"
            requests += "${request.method.value} $host ${request.url.encodedPath}"
            if (request.method == HttpMethod.Patch) {
                patchBodies += (request.body as TextContent).text
                duringPatch?.invoke()
            }
            val answer = answers[key]
            when {
                answer == "404" -> respond("Not Found", HttpStatusCode.NotFound)
                answer != null -> respond(answer, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                else -> respond("OK", statusFor[host] ?: HttpStatusCode.OK)
            }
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
            listening = db.listeningDao(),
        )
        listening = com.absreader.audio.ListeningRepository(
            db.listeningDao(), db.accountDao(), accounts, ProgressSyncScheduler(context), TrackerSyncScheduler(context), ServerClock(context),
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

    @Test fun `finishing the audiobook doesn't finish the ebook`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "both", 0.3, remoteAt = 1_000))
        val remote = AbsMediaProgress(libraryItemId = "both", isFinished = true, currentTime = 36_000.0, duration = 36_000.0, lastUpdate = 9_000)
        assertFalse(repo.applyRemote(a, remote))
        assertFalse(db.progressDao().get(a, "both")!!.isFinished)
        assertTrue(listening.applyRemote(a, remote))
        assertTrue(db.listeningDao().get(a, "both")!!.isFinished)
    }

    @Test fun `finishing the ebook doesn't finish the audiobook`() = runTest {
        val a = account("one.test")
        val remote = AbsMediaProgress(
            libraryItemId = "both", isFinished = true, ebookProgress = 1.0, ebookLocation = "epubcfi(/6/20!/4)",
            currentTime = 600.0, duration = 36_000.0, lastUpdate = 9_000,
        )
        assertTrue(repo.applyRemote(a, remote))
        assertTrue(db.progressDao().get(a, "both")!!.isFinished)
        assertTrue(listening.applyRemote(a, remote))
        val l = db.listeningDao().get(a, "both")!!
        assertFalse(l.isFinished)
        assertEquals(600.0, l.currentTime, 0.0)
    }

    @Test fun `an audiobook listened to the end doesn't finish the ebook being read`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "same", 0.3, remoteAt = 1_000))
        db.progressDao().upsert(row(a, "moved", 0.3, remoteAt = 1_000))
        val finished = AbsMediaProgress(
            libraryItemId = "same", isFinished = true, ebookProgress = 0.3, ebookLocation = "epubcfi(/6/4!/4)",
            currentTime = 36_000.0, duration = 36_000.0, lastUpdate = 9_000,
        )
        assertFalse(repo.applyRemote(a, finished))
        assertFalse(db.progressDao().get(a, "same")!!.isFinished)
        // Read further on another device as well: that position is taken, the finish isn't.
        assertTrue(repo.applyRemote(a, finished.copy(libraryItemId = "moved", ebookProgress = 0.5, ebookLocation = "epubcfi(/6/8!/4)")))
        val moved = db.progressDao().get(a, "moved")!!
        assertEquals(0.5, moved.progress, 0.0)
        assertFalse(moved.isFinished)
    }

    @Test fun `reading an ebook doesn't clear the finish of its audiobook`() = runTest {
        val a = account("one.test")
        db.listeningDao().upsert(com.absreader.data.db.ListeningEntity(a, "listened", 36_000.0, 36_000.0, true, 1_000, 1_000, false))
        db.progressDao().upsert(row(a, "listened", 0.4, dirty = true))
        db.progressDao().upsert(row(a, "ebook", 0.4, dirty = true))
        repo.pushDirty()
        val bodies = requests.filter { it.startsWith("PATCH") }.zip(patchBodies).associate { (request, body) ->
            request.substringAfterLast('/') to json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject
        }
        assertFalse("isFinished" in bodies.getValue("listened"))
        assertEquals("false", bodies.getValue("ebook")["isFinished"].toString())
    }

    @Test fun `a listening position saved offline is pushed and never clears a finish`() = runTest {
        val a = account("one.test")
        answers["GET /api/me/progress/audio"] = "404"
        listening.save(a, "audio", currentTime = 1_800.0, duration = 36_000.0, finished = false, onServer = false)
        assertTrue(db.listeningDao().get(a, "audio")!!.dirty)
        listening.pushDirty()
        assertTrue("PATCH one.test /api/me/progress/audio" in requests)
        val body = json.parseToJsonElement(patchBodies.single()).let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("1800.0", body["currentTime"].toString())
        assertFalse("isFinished" in body)
        assertFalse(db.listeningDao().get(a, "audio")!!.dirty)
    }

    @Test fun `a listening save that lands after signing out leaves nothing to push on the next sign-in`() = runTest {
        val a = account("one.test")
        db.accountDao().deleteAccountAndData(a)
        listening.save(a, "audio", currentTime = 1_800.0, duration = 36_000.0, finished = false, onServer = false)
        assertEquals(null, db.listeningDao().get(a, "audio"))
        // Signed in again later: the old position isn't sent over what was listened since.
        account("one.test")
        listening.pushDirty()
        assertTrue(requests.none { "/api/me/progress/audio" in it })
    }

    private fun audioRecord(time: Double, lastUpdate: Long, extra: String = "") =
        """{"libraryItemId":"audio","currentTime":$time,"duration":36000,"lastUpdate":$lastUpdate$extra}"""

    @Test fun `a position saved offline doesn't replace one listened to later elsewhere`() = runTest {
        val a = account("one.test")
        listening.save(a, "audio", currentTime = 3_600.0, duration = 36_000.0, finished = false, onServer = true)
        listening.save(a, "audio", currentTime = 3_700.0, duration = 36_000.0, finished = false, onServer = false)
        val later = db.listeningDao().get(a, "audio")!!.localUpdatedAt + 60_000
        answers["GET /api/me/progress/audio"] = audioRecord(10_800.0, later)
        listening.pushDirty()
        assertTrue(patchBodies.isEmpty())
        val row = db.listeningDao().get(a, "audio")!!
        assertEquals(10_800.0, row.currentTime, 0.0)
        assertFalse(row.dirty)
    }

    @Test fun `reading the ebook elsewhere doesn't throw away an offline listening position`() = runTest {
        val a = account("one.test")
        listening.save(a, "audio", currentTime = 3_600.0, duration = 36_000.0, finished = false, onServer = true)
        listening.save(a, "audio", currentTime = 3_700.0, duration = 36_000.0, finished = false, onServer = false)
        val later = db.listeningDao().get(a, "audio")!!.localUpdatedAt + 60_000
        // The record is newer, but its listening position is the one this device sent before.
        answers["GET /api/me/progress/audio"] = audioRecord(3_600.0, later, ""","ebookProgress":0.4""")
        listening.pushDirty()
        assertTrue("3700.0" in patchBodies.single())
        assertEquals(3_700.0, db.listeningDao().get(a, "audio")!!.currentTime, 0.0)
    }

    @Test fun `audiobooks discarded or hidden elsewhere leave continue listening`() = runTest {
        val a = account("one.test")
        fun row(id: String) = com.absreader.data.db.ListeningEntity(a, id, 60.0, 36_000.0, false, 1_000, 1_000, false)
        listOf("discarded", "hidden", "kept").forEach { db.listeningDao().upsert(row(it)) }
        db.listeningDao().upsert(row("unsent").copy(dirty = true))
        listening.syncAll(a) {
            listOf(
                com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "hidden", currentTime = 60.0, duration = 36_000.0, lastUpdate = 2_000, hideFromContinueListening = true),
                com.absreader.sync.abs.AbsMediaProgress(libraryItemId = "kept", currentTime = 60.0, duration = 36_000.0, lastUpdate = 1_000),
            )
        }
        assertEquals(null, db.listeningDao().get(a, "discarded"))
        assertTrue(db.listeningDao().get(a, "hidden")!!.hidden)
        assertFalse(db.listeningDao().get(a, "kept")!!.hidden)
        assertTrue(db.listeningDao().get(a, "unsent") != null)
        // Listening again shows it again.
        listening.save(a, "hidden", currentTime = 61.0, duration = 36_000.0, finished = false, onServer = true)
        assertFalse(db.listeningDao().get(a, "hidden")!!.hidden)
    }

    @Test fun `marking a finished audiobook's ebook as not finished reaches the server`() = runTest {
        val a = account("one.test")
        db.listeningDao().upsert(com.absreader.data.db.ListeningEntity(a, "both", 36_000.0, 36_000.0, true, 1_000, 1_000, false))
        repo.setFinished(a, "both", true)
        repo.setFinished(a, "both", false)
        repo.pushDirty()
        val body = json.parseToJsonElement(patchBodies.last()) as kotlinx.serialization.json.JsonObject
        assertEquals("false", body["isFinished"].toString())
        assertFalse(db.listeningDao().get(a, "both")!!.isFinished)
    }

    @Test fun `marking a book as not finished returns it to where it was read to`() = runTest {
        val a = account("one.test")
        repo.saveLocal(a, "ebook", """{"href":"c1","locations":{"totalProgression":0.03}}""", 0.03, "epubcfi(/6/4)", now = 1_000)
        repo.setFinished(a, "ebook", true)
        assertEquals(1.0, db.progressDao().get(a, "ebook")!!.progress, 0.0)
        repo.setFinished(a, "ebook", false)
        assertEquals(0.03, db.progressDao().get(a, "ebook")!!.progress, 0.0)
        // Said again, nothing moves.
        repo.setFinished(a, "ebook", false)
        assertEquals(0.03, db.progressDao().get(a, "ebook")!!.progress, 0.0)
        repo.pushDirty()
        val body = json.parseToJsonElement(patchBodies.last()) as kotlinx.serialization.json.JsonObject
        assertEquals("0.03", body["ebookProgress"].toString())
    }

    @Test fun `marking a book that was never read as not finished leaves it unread`() = runTest {
        val a = account("one.test")
        repo.setFinished(a, "audio", true)
        repo.setFinished(a, "audio", false)
        assertEquals(0.0, db.progressDao().get(a, "audio")!!.progress, 0.0)
        assertFalse(db.progressDao().get(a, "audio")!!.isFinished)
    }

    @Test fun `marking a book unread forgets its listening position too`() = runTest {
        val a = account("one.test")
        db.listeningDao().upsert(com.absreader.data.db.ListeningEntity(a, "both", 60.0, 36_000.0, false, 1_000, 1_000, true))
        repo.markUnread(a, "both")
        assertEquals(null, db.listeningDao().get(a, "both"))
    }

    @Test fun `saves made while listening don't schedule a tracker sync until it's paused`() = runTest {
        val a = account("one.test")
        val work = WorkManager.getInstance(context)
        fun scheduled() = work.getWorkInfosForUniqueWork("tracker-sync").get().any { !it.state.isFinished }
        work.cancelUniqueWork("tracker-sync").result.get()

        listening.setPlaying(a, "audio")
        listening.save(a, "audio", currentTime = 15.0, duration = 36_000.0, finished = false, onServer = true)
        listening.save(a, "audio", currentTime = 30.0, duration = 36_000.0, finished = false, onServer = true)
        assertEquals(30.0, db.listeningDao().get(a, "audio")!!.currentTime, 0.0)
        assertFalse(scheduled())

        listening.setPlaying(a, null)
        listening.save(a, "audio", currentTime = 31.0, duration = 36_000.0, finished = false, onServer = true)
        assertTrue(scheduled())
    }

    @Test fun `a position the session already saved isn't pushed again`() = runTest {
        val a = account("one.test")
        listening.save(a, "audio", currentTime = 90.0, duration = 36_000.0, finished = false, onServer = true)
        listening.pushDirty()
        assertTrue(requests.none { "/api/me/progress/audio" in it })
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

    @Test fun `hiding pushes the flag and keeps the position`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.3, remoteAt = 2_000))
        repo.hideFromContinueReading(a, "x", now = 3_000)
        val hidden = db.progressDao().get(a, "x")!!
        assertTrue(hidden.hidden && hidden.dirty)
        assertEquals(0.3, hidden.progress, 0.0)
        repo.pushDirty()
        assertTrue(patchBodies.single().contains("\"hideFromContinueListening\":true"))
        assertFalse(db.progressDao().get(a, "x")!!.dirty)
    }

    @Test fun `reading again unhides`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.3, remoteAt = 2_000).copy(hidden = true))
        repo.saveLocal(a, "x", null, 0.35, "epubcfi(/6/4!/4)", now = 3_000)
        assertFalse(db.progressDao().get(a, "x")!!.hidden)
        repo.pushDirty()
        assertTrue(patchBodies.single().contains("\"hideFromContinueListening\":false"))
    }

    @Test fun `a server copy hidden elsewhere hides the book here`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.3, remoteAt = 2_000))
        repo.applyRemote(
            a,
            AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.3, ebookLocation = "epubcfi(/6/4!/4)", lastUpdate = 4_000, hideFromContinueListening = true),
        )
        val local = db.progressDao().get(a, "x")!!
        assertTrue(local.hidden)
        assertEquals(4_000, local.remoteUpdatedAt)
    }

    @Test fun `marking unread deletes the server record by its own id`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "item1", 0.4, remoteAt = 2_000))
        answers["GET /api/me/progress/item1"] =
            """{"id":"prog-77","libraryItemId":"item1","ebookProgress":0.4,"lastUpdate":2000}"""
        repo.markUnread(a, "item1", now = 3_000)
        val pending = db.progressDao().get(a, "item1")!!
        assertEquals(0.0, pending.progress, 0.0)
        assertTrue(pending.discardPending && pending.dirty)
        repo.pushDirty()
        assertTrue("DELETE one.test /api/me/progress/prog-77" in requests)
        assertTrue(patchBodies.isEmpty())
        val done = db.progressDao().get(a, "item1")!!
        assertFalse(done.dirty || done.discardPending)
        // A late copy of the old record (e.g. a delayed socket event) doesn't bring it back.
        repo.applyRemote(a, AbsMediaProgress(libraryItemId = "item1", ebookProgress = 0.4, lastUpdate = 2_000))
        assertEquals(0.0, db.progressDao().get(a, "item1")!!.progress, 0.0)
    }

    @Test fun `marking unread offline keeps the delete queued`() = runTest {
        val a = account("down.test")
        statusFor["down.test"] = HttpStatusCode.ServiceUnavailable
        db.progressDao().upsert(row(a, "x", 0.4, remoteAt = 2_000))
        repo.markUnread(a, "x", now = 3_000)
        repo.pushDirty()
        assertTrue(db.progressDao().get(a, "x")!!.discardPending)
    }

    @Test fun `reading elsewhere after marking unread wins over the delete`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.4, remoteAt = 2_000))
        repo.markUnread(a, "x", now = 3_000)
        answers["GET /api/me/progress/x"] =
            """{"id":"p","libraryItemId":"x","ebookProgress":0.6,"ebookLocation":"epubcfi(/6/8!/4)","lastUpdate":5000}"""
        repo.pushDirty()
        assertTrue(requests.none { it.startsWith("DELETE") })
        assertEquals(0.6, db.progressDao().get(a, "x")!!.progress, 0.0)
    }

    @Test fun `a book marked unread on another device resets here`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "gone", 0.4, remoteAt = 2_000))
        db.progressDao().upsert(row(a, "kept", 0.5, remoteAt = 2_000))
        db.progressDao().upsert(row(a, "unpushed", 0.6, dirty = true))
        answers["GET /api/me"] =
            """{"id":"u","username":"u","mediaProgress":[{"libraryItemId":"kept","ebookProgress":0.5,"lastUpdate":2000}]}"""
        val listed = listOf(AbsMediaProgress(libraryItemId = "kept", ebookProgress = 0.5, lastUpdate = 2_000))
        assertTrue(repo.hasMissing(a, listed))
        repo.pullAll(a, AbsClient("https://one.test", http, StaticTokens))
        assertFalse(repo.hasMissing(a, listed))
        assertEquals(0.0, db.progressDao().get(a, "gone")!!.progress, 0.0)
        assertEquals(0.5, db.progressDao().get(a, "kept")!!.progress, 0.0)
        assertEquals(0.6, db.progressDao().get(a, "unpushed")!!.progress, 0.0)
    }

    @Test fun `a push doesn't mark clean a row the server replaced meanwhile`() = runTest {
        val a = account("one.test")
        db.progressDao().upsert(row(a, "x", 0.3, dirty = true))
        // A newer remote copy arrives (dirty -> false) while a push of the old row is in flight.
        repo.applyRemote(a, AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.8, ebookLocation = "epubcfi(/6/9!/4)", lastUpdate = 99_000))
        db.progressDao().markPushed(a, "x", pushedLocalUpdatedAt = 1_000, remoteUpdatedAt = 50_000)
        assertEquals(99_000, db.progressDao().get(a, "x")!!.remoteUpdatedAt)
    }

    /**
     * Reading back a few pages: the push of the page we left reaches the server after the turn back
     * was saved here, so the server stamps the old page later than our newer one. Its echo used to
     * replace our position and prompt "Read to X% on another device" for the page we just left.
     */
    @Test fun `the late echo of a page we turned back from is not taken for another device`() = runTest {
        val a = account("one.test")
        val start = System.currentTimeMillis()
        val pageN = "epubcfi(/6/10!/4/2/20)"
        val pageBack = "epubcfi(/6/10!/4/2/10)"
        repo.saveLocal(a, "x", "{}", 0.42, pageN, now = start - 10_000)
        var turnedBackAt = 0L
        duringPatch = {
            // The user turns back while the push of page N is on its way.
            turnedBackAt = System.currentTimeMillis()
            repo.saveLocal(a, "x", "{}", 0.41, pageBack, now = turnedBackAt)
            duringPatch = null
        }
        repo.pushDirty()
        assertTrue("the turn back stays unpushed", db.progressDao().get(a, "x")!!.dirty)

        // The server got page N after the turn back and echoes it on the socket.
        val echo = AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.42, ebookLocation = pageN, lastUpdate = turnedBackAt + 200)
        val changed = repo.applyRemoteAll(a, listOf(echo))
        assertEquals("no 'read on another device' prompt", emptyList<AbsMediaProgress>(), changed)
        val local = db.progressDao().get(a, "x")!!
        assertEquals(pageBack, local.ebookLocation)
        assertEquals(0.41, local.progress, 0.0)
        assertTrue(local.dirty)
        assertTrue("it beats the server's stale copy", local.localUpdatedAt > echo.lastUpdate)

        // Pushing again puts the server on the page we're on.
        repo.pushDirty()
        assertTrue(patchBodies.last().contains(pageBack))
        assertFalse(db.progressDao().get(a, "x")!!.dirty)
    }

    @Test fun `the same echo after the push went through cleanly is also ignored`() = runTest {
        val a = account("one.test")
        val start = System.currentTimeMillis()
        val pageN = "epubcfi(/6/10!/4/2/20)"
        val pageBack = "epubcfi(/6/10!/4/2/10)"
        repo.saveLocal(a, "x", "{}", 0.42, pageN, now = start - 10_000)
        repo.pushDirty()
        repo.saveLocal(a, "x", "{}", 0.41, pageBack, now = start - 5_000)
        repo.pushDirty()
        assertFalse(db.progressDao().get(a, "x")!!.dirty)
        // A slow, earlier request for page N lands last.
        val echo = AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.42, ebookLocation = pageN, lastUpdate = System.currentTimeMillis() + 500)
        assertEquals(emptyList<AbsMediaProgress>(), repo.applyRemoteAll(a, listOf(echo)))
        val local = db.progressDao().get(a, "x")!!
        assertEquals(pageBack, local.ebookLocation)
        assertTrue("re-pushed so the server ends on our page", local.dirty)
    }

    @Test fun `another device's position is still offered after we pushed`() = runTest {
        val a = account("one.test")
        val start = System.currentTimeMillis()
        repo.saveLocal(a, "x", "{}", 0.42, "epubcfi(/6/10!/4/2/20)", now = start - 10_000)
        repo.pushDirty()
        val theirs = AbsMediaProgress(libraryItemId = "x", ebookProgress = 0.7, ebookLocation = "epubcfi(/6/14!/4/2)", lastUpdate = System.currentTimeMillis() + 500)
        assertEquals(listOf("x"), repo.applyRemoteAll(a, listOf(theirs)).map { it.libraryItemId })
        assertEquals(0.7, db.progressDao().get(a, "x")!!.progress, 0.0)
    }
}

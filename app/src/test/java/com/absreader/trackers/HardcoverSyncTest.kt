package com.absreader.trackers

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.absreader.annotations.AnnotationRepository
import com.absreader.data.db.AnnotationType
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.ProgressEntity
import com.absreader.data.db.TrackerLinkEntity
import com.absreader.data.secure.TokenCipher
import com.absreader.trackers.hardcover.HardcoverAuth
import com.absreader.trackers.hardcover.HardcoverService
import com.absreader.trackers.hardcover.HardcoverTracker
import com.absreader.trackers.hardcover.JournalMode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

/** Ratings, read dates and the reading journal, end to end against a fake Hardcover. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class HardcoverSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private lateinit var db: AppDatabase
    private lateinit var credentials: TrackerCredentials

    /** GraphQL requests the fake server got: operation text and variables. */
    private val requests = mutableListOf<Pair<String, kotlinx.serialization.json.JsonObject>>()
    /** Answers by the first matching marker in the query; anything else gets an empty data object. */
    private val answers = mutableListOf<Pair<String, String>>()
    private var status = HttpStatusCode.OK
    private var statusBody = "{}"

    private lateinit var tracker: HardcoverTracker
    private lateinit var service: HardcoverService
    private lateinit var repo: TrackerRepository
    private lateinit var annotations: AnnotationRepository

    @Before fun setUp() {
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, Configuration.Builder().setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor()).build())
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        credentials = TrackerCredentials(context, TokenCipher { key }, json)
        val http = HttpClient(MockEngine { request ->
            val body = json.parseToJsonElement((request.body as TextContent).text).jsonObject
            val query = body["query"]!!.jsonPrimitive.content
            requests += query to (body["variables"]?.jsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap()))
            if (status != HttpStatusCode.OK) return@MockEngine respond(statusBody, status, headersOf(HttpHeaders.ContentType, "application/json"))
            val data = answers.firstOrNull { it.first in query }?.second ?: """{"data":{}}"""
            respond(data, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
        tracker = HardcoverTracker(http, json, HardcoverAuth(http, credentials), credentials)
        service = HardcoverService(tracker)
        val scheduler = TrackerSyncScheduler(context)
        repo = TrackerRepository(
            listOf(tracker), db.trackerLinkDao(), db.bookDao(), db.progressDao(), credentials, scheduler,
            service, db.annotationDao(), journalSpacingMs = 0,
        )
        annotations = AnnotationRepository(db.annotationDao(), credentials, scheduler)
    }

    @After fun tearDown() {
        // The preferences store outlives a test in the same process: leave it as a fresh install has it.
        kotlinx.coroutines.runBlocking {
            credentials.setHardcover(null)
            credentials.setJournalMode(JournalMode.Off)
            credentials.updateJournalDeletes { emptySet() }
        }
        db.close()
    }

    private suspend fun connect() =
        credentials.setHardcover(OAuthTokens("token", null, expiresAt = Long.MAX_VALUE, userId = 7, username = "me", apiToken = true))

    private suspend fun linkBook(userBookId: String? = "5") = db.trackerLinkDao().upsert(
        TrackerLinkEntity("a", "item", TrackerId.Hardcover.name, remoteBookId = "100", editionId = "200", title = "Dune", pages = 600, userBookId = userBookId),
    )

    private fun calls(marker: String) = requests.filter { marker in it.first }

    @Test fun `a queued rating and review are sent and cleared`() = runTest {
        connect()
        linkBook()
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        assertTrue(repo.rate("a", "item", 4.5, "Great book", spoilers = false))
        assertTrue(db.trackerLinkDao().get("a", "item", "Hardcover")!!.ratingPending)

        repo.pushAll()
        val sent = calls("update_user_book(").single().second
        assertEquals("5", sent["id"]!!.jsonPrimitive.content)
        val o = sent["o"]!!.jsonObject
        assertEquals("4.5", o["rating"]!!.jsonPrimitive.content)
        assertEquals("Great book", o["review_markdown"]!!.jsonPrimitive.content)
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertFalse(link.ratingPending)
        assertNull(link.lastError)
    }

    @Test fun `rating a book with no Hardcover entry adds it as read first`() = runTest {
        connect()
        linkBook(userBookId = null)
        answers += "insert_user_book(" to """{"data":{"insert_user_book":{"id":31,"error":null}}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":31,"error":null}}}"""
        answers += "user_books(" to """{"data":{"user_books":[]}}"""
        repo.rate("a", "item", 3.0, null, spoilers = false)
        repo.pushAll()
        val added = calls("insert_user_book(").single().second["o"]!!.jsonObject
        assertEquals("3", added["status_id"]!!.jsonPrimitive.content)
        assertEquals("31", calls("update_user_book(").single().second["id"]!!.jsonPrimitive.content)
        assertEquals("31", db.trackerLinkDao().get("a", "item", "Hardcover")!!.userBookId)
    }

    @Test fun `a missing reviews permission keeps the rating queued and says why`() = runTest {
        connect()
        linkBook()
        status = HttpStatusCode.Forbidden
        statusBody = """{"error":"insufficient_scope","error_description":"Missing scopes: write:reviews","scope":"write:reviews"}"""
        repo.rate("a", "item", 5.0, "Review", spoilers = false)
        repo.pushAll()
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertTrue(link.ratingPending)
        assertTrue(link.lastError.orEmpty(), "write:reviews" in link.lastError.orEmpty())
    }

    @Test fun `marking read gives the open read a finish date`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":300,"edition":{"pages":600}}]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "query LatestRead" to """{"data":{"user_book_reads":[{"id":9,"started_at":"2026-11-02","finished_at":null}]}}"""
        answers += "update_user_book_read(" to """{"data":{"update_user_book_read":{"id":9,"error":null}}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600, editionId = "200"), ReadingStatus.Read, 1.0, PushResult())
        val o = calls("update_user_book_read(").single().second["o"]!!.jsonObject
        assertEquals(java.time.LocalDate.now().toString(), o["finished_at"]!!.jsonPrimitive.content)
        assertEquals("2026-11-02", o["started_at"]!!.jsonPrimitive.content)
        assertEquals("600", o["progress_pages"]!!.jsonPrimitive.content)
    }

    @Test fun `a read Hardcover already closed isn't touched again`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":3,"user_book_reads":[]}]}}"""
        answers += "query LatestRead" to """{"data":{"user_book_reads":[{"id":9,"started_at":"2026-11-02","finished_at":"2026-12-01"}]}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult())
        assertTrue(calls("update_user_book_read(").isEmpty())
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `a book marked read without any read gets one`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":1,"user_book_reads":[]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "query LatestRead" to """{"data":{"user_book_reads":[]}}"""
        answers += "insert_user_book_read(" to """{"data":{"insert_user_book_read":{"id":12,"error":null}}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult())
        val call = calls("insert_user_book_read(").single().second
        assertEquals("5", call["ub"]!!.jsonPrimitive.content)
        assertEquals(java.time.LocalDate.now().toString(), call["o"]!!.jsonObject["finished_at"]!!.jsonPrimitive.content)
    }

    @Test fun `highlights post to the journal, edits update and deletes remove them`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":501,"errors":null}}}"""
        answers += "update_reading_journal(" to """{"data":{"update_reading_journal":{"id":501,"errors":null}}}"""
        answers += "delete_reading_journal(" to """{"data":{"delete_reading_journal":{"id":501}}}"""

        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Fear is the mind-killer.")
        annotations.add("a", "item", AnnotationType.Bookmark, "{}", 0.3, text = "page")
        repo.pushAll()
        val posted = calls("insert_reading_journal(").single().second["o"]!!.jsonObject
        assertEquals("quote", posted["event"]!!.jsonPrimitive.content)
        assertEquals("100", posted["book_id"]!!.jsonPrimitive.content)
        assertEquals("3", posted["privacy_setting_id"]!!.jsonPrimitive.content)
        // Page 120 of the matched edition's 600.
        val position = posted["metadata"]!!.jsonObject["position"]!!.jsonObject
        assertEquals("120", position["value"]!!.jsonPrimitive.content)
        assertEquals("600", position["possible"]!!.jsonPrimitive.content)
        val saved = db.annotationDao().get(id)!!
        assertEquals(501L, saved.journalId)
        assertFalse(saved.journalPending)

        annotations.update(saved.copy(note = "Litany"))
        repo.pushAll()
        val edited = calls("update_reading_journal(").single().second
        assertEquals("501", edited["id"]!!.jsonPrimitive.content)
        assertEquals("note", edited["o"]!!.jsonObject["event"]!!.jsonPrimitive.content)
        assertEquals("120", edited["o"]!!.jsonObject["metadata"]!!.jsonObject["position"]!!.jsonObject["value"]!!.jsonPrimitive.content)

        annotations.delete(id)
        repo.pushAll()
        assertEquals("501", calls("delete_reading_journal(").single().second["id"]!!.jsonPrimitive.content)
        assertTrue(credentials.journalDeletes().isEmpty())
    }

    @Test fun `journal posting off by default, and highlights wait for a match`() = runTest {
        connect()
        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Quote")
        assertFalse(db.annotationDao().get(id)!!.journalPending)

        // Posting the book's highlights before it's matched: they wait.
        assertEquals(1, repo.postHighlightsToJournal("a", "item"))
        repo.pushAll()
        assertTrue(calls("insert_reading_journal(").isEmpty())
        assertTrue(db.annotationDao().get(id)!!.journalPending)

        linkBook()
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":9,"errors":null}}}"""
        repo.pushAll()
        assertEquals(9L, db.annotationDao().get(id)!!.journalId)
        // Already posted: asking again finds nothing new.
        assertEquals(0, repo.postHighlightsToJournal("a", "item"))
    }

    @Test fun `stats survive a part the connection can't read`() = runTest {
        connect()
        answers += "query Goals" to """{"errors":[{"message":"field 'goals' not found in type: 'query_root'"}]}"""
        answers += "query YearReads" to
            """{"data":{"user_book_reads":[{"finished_at":"${java.time.LocalDate.now().year}-01-15","edition":{"pages":200},"user_book":{"rating":4,"book":{"id":1,"title":"A"}}}]}}"""
        answers += "query Counts" to
            """{"data":{"want":{"aggregate":{"count":3}},"reading":{"aggregate":{"count":1}},"read":{"aggregate":{"count":9}},"rated":{"aggregate":{"count":2,"avg":{"rating":4.0}}}}}"""
        answers += "query Shelf" to """{"data":{"user_books":[]}}"""
        val stats = service.stats()
        assertEquals(1, stats.booksThisYear)
        assertEquals(200, stats.pagesThisYear)
        assertEquals(9, stats.counts!!.read)
        assertTrue(stats.goals.isEmpty())
        assertTrue(stats.problems.single().startsWith("Goals"))
    }

    @Test fun `progress sync still works alongside the extras`() = runTest {
        connect()
        linkBook()
        db.progressDao().upsert(ProgressEntity("a", "item", null, 0.5, null, false, 1, 0, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":100,"edition":{"pages":600}}]}]}}"""
        answers += "update_user_book_read(" to """{"data":{"update_user_book_read":{"id":9,"error":null}}}"""
        repo.pushAll()
        assertEquals("300", calls("update_user_book_read(").single().second["o"]!!.jsonObject["progress_pages"]!!.jsonPrimitive.content)
        assertEquals("Reading", db.trackerLinkDao().get("a", "item", "Hardcover")!!.lastPushedStatus)
    }
}

package com.absreader.trackers

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.absreader.annotations.AnnotationRepository
import com.absreader.data.db.AnnotationType
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.BookEntity
import com.absreader.data.db.ListeningEntity
import com.absreader.data.db.ProgressEntity
import com.absreader.data.db.TrackerLinkEntity
import com.absreader.data.secure.TokenCipher
import com.absreader.trackers.hardcover.HardcoverAuth
import com.absreader.trackers.hardcover.HardcoverService
import com.absreader.trackers.hardcover.HardcoverTracker
import com.absreader.trackers.hardcover.JournalMode
import com.absreader.trackers.hardcover.RatingUpdate
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.launch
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
    /** Runs as each request arrives, before it's answered: to change things mid-sync. */
    private var onRequest: suspend (String) -> Unit = {}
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
            onRequest(query)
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
            service, db.annotationDao(), journalSpacingMs = 0, listening = db.listeningDao(),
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
        assertTrue(repo.rate("a", "item", RatingUpdate(4.5, "Great book", spoilers = false)))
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
        repo.rate("a", "item", RatingUpdate(3.0, null, spoilers = false))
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
        repo.rate("a", "item", RatingUpdate(5.0, "Review", spoilers = false))
        repo.pushAll()
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertTrue(link.ratingPending)
        assertTrue(link.lastError.orEmpty(), "write:reviews" in link.lastError.orEmpty())
    }

    @Test fun `marking read gives the open read a finish date`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":300,"started_at":"2026-11-02","edition":{"pages":600}}]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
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
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult(status = ReadingStatus.Read))
        assertTrue(calls("update_user_book_read(").isEmpty())
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `a book finished here without any read gets one`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":1,"user_book_reads":[]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "query ReadFinishedOn" to """{"data":{"user_book_reads":[]}}"""
        answers += "insert_user_book_read(" to """{"data":{"insert_user_book_read":{"id":12,"error":null}}}"""
        // Pushed as Want to Read before, so it was finished after it was matched: today.
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult(status = ReadingStatus.WantToRead))
        val call = calls("insert_user_book_read(").single().second
        assertEquals("5", call["ub"]!!.jsonPrimitive.content)
        assertEquals(java.time.LocalDate.now().toString(), call["o"]!!.jsonObject["finished_at"]!!.jsonPrimitive.content)
    }

    // --- audiobooks ------------------------------------------------------------------------

    private val ebookRead = """{"id":9,"progress_pages":300,"started_at":"2026-11-02","edition":{"id":200,"pages":600,"reading_format_id":4}}"""

    @Test fun `listening starts a read of its own on the audiobook edition, in seconds`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$ebookRead]}]}}"""
        answers += "mutation StartListening" to """{"data":{"insert_user_book_read":{"id":21,"error":null}}}"""
        val result = tracker.push(
            TrackerBook("100", "Dune", pages = 600, editionId = "200"), ReadingStatus.Reading, 0.5, PushResult(),
            AudioEdition("300", 36_000),
        )
        val call = calls("mutation StartListening").single().second
        assertEquals("5", call["ub"]!!.jsonPrimitive.content)
        val o = call["o"]!!.jsonObject
        assertEquals("18000", o["progress_seconds"]!!.jsonPrimitive.content)
        assertEquals("300", o["edition_id"]!!.jsonPrimitive.content)
        assertNull(o["progress_pages"])
        // The ebook's read is left as it was.
        assertTrue(calls("update_user_book_read(").none { it.second["id"]?.jsonPrimitive?.content == "9" })
        assertEquals("21", result.readId)
    }

    /** Hardcover's own read for a book added on the audiobook edition: no progress yet. */
    private val newAudioRead = """{"id":31,"progress_pages":null,"started_at":"2026-12-29","edition":{"id":300,"pages":null,"reading_format_id":2}}"""

    /** Answers the entry lookups after the book is added with [lookups] in turn, then the last one again. */
    private fun addedBookShowsAs(vararg lookups: String) {
        answers += "mutation Add(" to """{"data":{"insert_user_book":{"id":5,"error":null}}}"""
        answers += "mutation Listened" to """{"data":{"update_user_book_read":{"id":31,"error":null}}}"""
        answers += "mutation StartListening" to """{"data":{"insert_user_book_read":{"id":32,"error":null}}}"""
        onRequest = { query ->
            if ("query Mine" in query) {
                answers.removeAll { it.first == "query Mine" }
                val look = calls("query Mine").size - 2
                val rows = if (look < 0) "" else lookups[minOf(look, lookups.lastIndex)]
                answers += "query Mine" to """{"data":{"user_books":[$rows]}}"""
            }
        }
    }

    private suspend fun listenToNewBook() = tracker.push(
        TrackerBook("100", "Beyond Order", pages = 432, editionId = "200"), ReadingStatus.Reading, 0.5, PushResult(), AudioEdition("300", 36_000),
    )

    @Test fun `a newly added audiobook gets its time once Hardcover shows the entry and its read`() = runTest {
        connect()
        addedBookShowsAs(
            "",
            """{"id":5,"status_id":2,"user_book_reads":[]}""",
            """{"id":5,"status_id":2,"user_book_reads":[$newAudioRead]}""",
        )
        val result = listenToNewBook()
        assertEquals(1, calls("mutation Add(").size)
        val call = calls("mutation Listened").single().second
        assertEquals("31", call["id"]!!.jsonPrimitive.content)
        assertEquals("18000", call["o"]!!.jsonObject["progress_seconds"]!!.jsonPrimitive.content)
        // No second read next to Hardcover's own.
        assertTrue(calls("mutation StartListening").isEmpty())
        assertEquals("31", result.readId)
    }

    @Test fun `a newly added audiobook without a read of its own gets one`() = runTest {
        connect()
        addedBookShowsAs("""{"id":5,"status_id":2,"user_book_reads":[]}""")
        assertEquals("32", listenToNewBook().readId)
        assertEquals("5", calls("mutation StartListening").single().second["ub"]!!.jsonPrimitive.content)
    }

    @Test fun `an added book that doesn't show yet is synced again later, without an error`() = runTest {
        connect()
        linkBook(userBookId = null)
        db.trackerLinkDao().upsert(db.trackerLinkDao().get("a", "item", "Hardcover")!!.copy(audioEditionId = "300", audioSeconds = 36_000))
        db.listeningDao().upsert(ListeningEntity("a", "item", currentTime = 18_000.0, duration = 36_000.0, isFinished = false, localUpdatedAt = 1, remoteUpdatedAt = 0, dirty = false))
        addedBookShowsAs("")
        assertTrue(repo.pushAll())
        assertNull(db.trackerLinkDao().get("a", "item", "Hardcover")!!.lastError)
        assertTrue(calls("mutation Listened").isEmpty())
        // The next sync finds the entry and sends the time, without adding the book again.
        onRequest = {}
        answers.removeAll { it.first == "query Mine" }
        answers += "query Mine" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$newAudioRead]}]}}"""
        assertFalse(repo.pushAll())
        assertEquals(1, calls("mutation Add(").size)
        assertEquals("18000", calls("mutation Listened").single().second["o"]!!.jsonObject["progress_seconds"]!!.jsonPrimitive.content)
    }

    @Test fun `listening updates the open audiobook read and keeps its start date`() = runTest {
        connect()
        val audioRead = """{"id":11,"progress_pages":null,"started_at":"2026-12-01","edition":{"id":300,"pages":null,"reading_format_id":2}}"""
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$ebookRead,$audioRead]}]}}"""
        answers += "mutation Listened" to """{"data":{"update_user_book_read":{"id":11,"error":null}}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Reading, 0.25, PushResult(), AudioEdition("300", 36_000))
        val call = calls("mutation Listened").single().second
        assertEquals("11", call["id"]!!.jsonPrimitive.content)
        val o = call["o"]!!.jsonObject
        assertEquals("9000", o["progress_seconds"]!!.jsonPrimitive.content)
        assertEquals("2026-12-01", o["started_at"]!!.jsonPrimitive.content)
    }

    @Test fun `reading still updates the ebook read when an audiobook read is open`() = runTest {
        connect()
        val audioRead = """{"id":11,"started_at":"2026-12-01","edition":{"id":300,"reading_format_id":2}}"""
        // Newest first: the audiobook read comes before the ebook's.
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$audioRead,$ebookRead]}]}}"""
        answers += "update_user_book_read(" to """{"data":{"update_user_book_read":{"id":9,"error":null}}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600, editionId = "200"), ReadingStatus.Reading, 0.6, PushResult())
        val call = calls("update_user_book_read(").single().second
        assertEquals("9", call["id"]!!.jsonPrimitive.content)
        assertEquals("360", call["o"]!!.jsonObject["progress_pages"]!!.jsonPrimitive.content)
    }

    @Test fun `finishing the audiobook closes its read at the full length`() = runTest {
        connect()
        val audioRead = """{"id":11,"started_at":"2026-12-01","edition":{"id":300,"reading_format_id":2}}"""
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$ebookRead,$audioRead]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "mutation FinishRead" to """{"data":{"update_user_book_read":{"id":11,"error":null}}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult(), AudioEdition("300", 36_000))
        val call = calls("mutation FinishRead").single().second
        assertEquals("11", call["id"]!!.jsonPrimitive.content)
        val o = call["o"]!!.jsonObject
        assertEquals("36000", o["progress_seconds"]!!.jsonPrimitive.content)
        assertEquals("300", o["edition_id"]!!.jsonPrimitive.content)
        assertNull(o["progress_pages"])
    }

    @Test fun `the audiobook edition with the item's ASIN is preferred`() {
        val book = json.parseToJsonElement(
            """{"default_audio_edition":{"id":300,"audio_seconds":36000,"asin":"B000AAA"},
               "audio_editions":[{"id":300,"audio_seconds":36000,"asin":"B000AAA"},{"id":301,"audio_seconds":40000,"asin":"B000BBB"},
               {"id":302,"audio_seconds":null,"asin":"B000CCC"}]}""",
        ).jsonObject
        assertEquals(AudioEdition("301", 40_000), com.absreader.trackers.hardcover.HardcoverParsing.audioEdition(book, "b000bbb"))
        assertEquals(AudioEdition("300", 36_000), com.absreader.trackers.hardcover.HardcoverParsing.audioEdition(book, null))
        // An edition without a length can't take progress in seconds.
        assertEquals(AudioEdition("300", 36_000), com.absreader.trackers.hardcover.HardcoverParsing.audioEdition(book, "B000CCC"))
    }

    @Test fun `a sync pushes listening on the audiobook edition and reading on its own`() = runTest {
        connect()
        linkBook()
        db.bookDao().upsert(BookEntity("a", "item", "lib", "Dune", "Frank Herbert", null, null, "epub", asin = "B000BBB"))
        db.listeningDao().upsert(ListeningEntity("a", "item", currentTime = 900.0, duration = 3600.0, isFinished = false, localUpdatedAt = 1, remoteUpdatedAt = 1, dirty = false))
        answers += "books_by_pk" to """{"data":{"books_by_pk":{"default_audio_edition":{"id":300,"audio_seconds":3600,"asin":"B000AAA"},
            "audio_editions":[{"id":301,"audio_seconds":3600,"asin":"B000BBB"}]}}}"""
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[$ebookRead]}]}}"""
        answers += "mutation StartListening" to """{"data":{"insert_user_book_read":{"id":21,"error":null}}}"""
        repo.pushAll()
        val o = calls("mutation StartListening").single().second["o"]!!.jsonObject
        assertEquals("900", o["progress_seconds"]!!.jsonPrimitive.content)
        assertEquals("301", o["edition_id"]!!.jsonPrimitive.content)
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertEquals("301", link.audioEditionId)
        assertEquals(3600, link.audioSeconds)
        assertEquals("21", link.audioReadId)
        assertEquals(0.25, link.audioLastPushedProgress!!, 1e-9)
        assertNull(link.lastPushedProgress)
        assertNull(link.lastError)

        // Nothing moved: no second push, and no second edition lookup.
        requests.clear()
        repo.pushAll()
        assertTrue(calls("books_by_pk").isEmpty())
        assertTrue(calls("StartListening").isEmpty() && calls("Listened").isEmpty())
    }

    @Test fun `listening isn't pushed when Hardcover has no audiobook edition`() = runTest {
        connect()
        linkBook()
        db.listeningDao().upsert(ListeningEntity("a", "item", 900.0, 3600.0, false, 1, 1, false))
        answers += "books_by_pk" to """{"data":{"books_by_pk":{"default_audio_edition":null,"audio_editions":[]}}}"""
        repo.pushAll()
        assertTrue(calls("StartListening").isEmpty())
        assertTrue(calls("update_user_book_read(").isEmpty())
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertNull(link.audioEditionId)
        assertTrue(link.audioLookupAt != null)
        requests.clear()
        repo.pushAll()
        assertTrue(calls("books_by_pk").isEmpty())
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

    private suspend fun linkBoth(change: (TrackerLinkEntity) -> TrackerLinkEntity = { it }) {
        linkBook()
        db.trackerLinkDao().upsert(change(db.trackerLinkDao().get("a", "item", "Hardcover")!!.copy(audioEditionId = "300", audioSeconds = 36_000)))
    }

    @Test fun `sync now sends only the kind used last when nothing moved`() = runTest {
        connect()
        // The ebook was finished after listening to a quarter of the audiobook.
        linkBoth { it.copy(lastPushedStatus = "Read", lastPushedProgress = 1.0, audioLastPushedStatus = "Reading", audioLastPushedProgress = 0.25) }
        db.progressDao().upsert(ProgressEntity("a", "item", null, 1.0, null, true, 2_000, 2_000, dirty = false))
        db.listeningDao().upsert(ListeningEntity("a", "item", 9_000.0, 36_000.0, false, 1_000, 1_000, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":3,"user_book_reads":[]}]}}"""
        repo.pushAll(force = true)
        // The book stays Read, and no read is added.
        assertTrue(calls("update_user_book(").isEmpty())
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `sync now after finishing the audiobook adds no more reads`() = runTest {
        connect()
        linkBoth { it.copy(lastPushedStatus = "Reading", lastPushedProgress = 0.5, audioLastPushedStatus = "Read", audioLastPushedProgress = 1.0) }
        db.progressDao().upsert(ProgressEntity("a", "item", null, 0.5, null, false, 1_000, 1_000, dirty = false))
        db.listeningDao().upsert(ListeningEntity("a", "item", 36_000.0, 36_000.0, true, 2_000, 2_000, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":3,"user_book_reads":[]}]}}"""
        answers += "query ReadFinishedOn" to """{"data":{"user_book_reads":[]}}"""
        repo.pushAll(force = true)
        assertTrue(calls("update_user_book(").isEmpty())
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `the kind used last decides the book's status`() = runTest {
        connect()
        linkBoth()
        db.progressDao().upsert(ProgressEntity("a", "item", null, 1.0, null, true, 2_000, 0, dirty = false))
        db.listeningDao().upsert(ListeningEntity("a", "item", 9_000.0, 36_000.0, false, 1_000, 1_000, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":1,"user_book_reads":[]}]}}"""
        answers += "mutation Status" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "insert_user_book_read(" to """{"data":{"insert_user_book_read":{"id":10,"error":null}}}"""
        repo.pushAll()
        assertEquals(listOf("2", "3"), calls("mutation Status").map { it.second["s"]!!.jsonPrimitive.content })
    }

    // --- Regressions found reviewing PR 18 -------------------------------------------------------

    private fun sentBookUpdate() = calls("update_user_book(").single().second["o"]!!.jsonObject

    @Test fun `a review written with the stars untouched keeps the rating`() = runTest {
        connect()
        linkBook()
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        // The sheet couldn't load the current rating (offline), so its stars started empty.
        repo.rate("a", "item", RatingUpdate.of(null, null, false, rating = null, review = "Loved it", spoilers = false)!!)
        repo.pushAll()
        val o = sentBookUpdate()
        assertFalse("rating" in o)
        assertEquals("Loved it", o["review_markdown"]!!.jsonPrimitive.content)
    }

    @Test fun `clearing the stars and the review removes them on Hardcover`() = runTest {
        connect()
        linkBook()
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        repo.rate("a", "item", RatingUpdate.of(4.0, "Old", false, rating = null, review = "  ", spoilers = false)!!)
        repo.pushAll()
        val o = sentBookUpdate()
        assertEquals(kotlinx.serialization.json.JsonNull, o["rating"])
        assertEquals(kotlinx.serialization.json.JsonNull, o["review_markdown"])
    }

    @Test fun `a second change while offline keeps the first one queued`() = runTest {
        connect()
        linkBook()
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        repo.rate("a", "item", RatingUpdate(4.0, null, spoilers = false))
        repo.rate("a", "item", RatingUpdate(null, "Later thoughts", spoilers = true))
        repo.pushAll()
        val o = sentBookUpdate()
        assertEquals("4.0", o["rating"]!!.jsonPrimitive.content)
        assertEquals("Later thoughts", o["review_markdown"]!!.jsonPrimitive.content)
        assertEquals("true", o["review_has_spoilers"]!!.jsonPrimitive.content)
    }

    @Test fun `a rating made while progress is being sent isn't lost`() = runTest {
        connect()
        linkBook()
        db.progressDao().upsert(ProgressEntity("a", "item", null, 0.5, null, false, 1, 0, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":100,"edition":{"pages":600}}]}]}}"""
        answers += "update_user_book_read(" to """{"data":{"update_user_book_read":{"id":9,"error":null}}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        onRequest = { q -> if ("update_user_book_read(" in q) repo.rate("a", "item", RatingUpdate(5.0, null, spoilers = false)) }
        repo.pushAll()
        assertEquals("5.0", calls("update_user_book(").single().second["o"]!!.jsonObject["rating"]!!.jsonPrimitive.content)
        val link = db.trackerLinkDao().get("a", "item", "Hardcover")!!
        assertEquals("Reading", link.lastPushedStatus)
        assertFalse(link.ratingPending)
    }

    @Test fun `a book matched after it was finished doesn't get a read dated today`() = runTest {
        connect()
        linkBook(userBookId = null)
        db.progressDao().upsert(ProgressEntity("a", "item", null, 1.0, null, true, 1, 0, dirty = false))
        // Already Read on Hardcover, with no reads recorded (an imported library).
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":3,"user_book_reads":[]}]}}"""
        repo.pushAll()
        assertTrue(calls("insert_user_book_read(").isEmpty())
        assertTrue(calls("update_user_book_read(").isEmpty())
        assertEquals("Read", db.trackerLinkDao().get("a", "item", "Hardcover")!!.lastPushedStatus)
    }

    /** Three matched books on Hardcover, all sent already. */
    private suspend fun linkThreeSentBooks() {
        for (n in 1..3) {
            db.trackerLinkDao().upsert(
                TrackerLinkEntity(
                    "a", "item$n", TrackerId.Hardcover.name, remoteBookId = "10$n", title = "Book $n", pages = 600,
                    lastPushedStatus = "Reading", lastPushedProgress = 0.5, lastSyncedAt = 1_000,
                ),
            )
            db.progressDao().upsert(ProgressEntity("a", "item$n", null, 0.5, null, false, 1, 0, dirty = false))
        }
        answers += "query Mine" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":1}]}]}}"""
        answers += "update_user_book_read(" to """{"data":{"update_user_book_read":{"id":9,"error":null}}}"""
    }

    /** The Hardcover ids of the books looked up, in order. */
    private fun booksAsked() = calls("query Mine").map { it.second["b"]!!.jsonPrimitive.content }

    @Test fun `updating one book now sends only that book, and others that moved`() = runTest {
        connect()
        linkThreeSentBooks()
        db.progressDao().upsert(ProgressEntity("a", "item3", null, 0.7, null, false, 1, 0, dirty = false))
        assertFalse(repo.pushAll(force = true, only = BookKey("a", "item2"), forcedAt = 2_000))
        assertEquals(setOf("102", "103"), booksAsked().toSet())
    }

    @Test fun `a rate limited sync stops, and the retry sends only the books left`() = runTest {
        connect()
        linkThreeSentBooks()
        statusBody = "Throttled"
        onRequest = { if (calls("query Mine").size == 2) status = HttpStatusCode.TooManyRequests }
        assertTrue(repo.pushAll(force = true, forcedAt = 2_000))
        val first = booksAsked()
        // The second book was refused and the third wasn't tried.
        assertEquals(2, first.size)
        assertEquals(1, db.trackerLinkDao().getEnabled().count { it.lastError != null })

        onRequest = {}
        status = HttpStatusCode.OK
        requests.clear()
        assertFalse(repo.pushAll(force = true, forcedAt = 2_000))
        assertEquals(setOf("101", "102", "103") - first[0], booksAsked().toSet())
        assertTrue(db.trackerLinkDao().getEnabled().all { it.lastError == null })
    }

    @Test fun `syncing a read book again doesn't add another read`() = runTest {
        connect()
        db.trackerLinkDao().upsert(
            TrackerLinkEntity(
                "a", "item", TrackerId.Hardcover.name, remoteBookId = "100", title = "Dune", pages = 600,
                userBookId = "5", readId = "9", lastPushedStatus = "Read", lastPushedProgress = 1.0,
            ),
        )
        db.progressDao().upsert(ProgressEntity("a", "item", null, 1.0, null, true, 1, 0, dirty = false))
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":3,"user_book_reads":[]}]}}"""
        answers += "query ReadFinishedOn" to """{"data":{"user_book_reads":[]}}"""
        repo.pushAll(force = true)
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `a read Hardcover closed itself when the status changed isn't added again`() = runTest {
        connect()
        answers += "user_books(where" to """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[]}]}}"""
        answers += "update_user_book(" to """{"data":{"update_user_book":{"id":5,"error":null}}}"""
        answers += "query ReadFinishedOn" to """{"data":{"user_book_reads":[{"id":9}]}}"""
        tracker.push(TrackerBook("100", "Dune", pages = 600), ReadingStatus.Read, 1.0, PushResult(status = ReadingStatus.Reading))
        assertEquals(java.time.LocalDate.now().toString(), calls("query ReadFinishedOn").single().second["d"]!!.jsonPrimitive.content)
        assertTrue(calls("insert_user_book_read(").isEmpty())
    }

    @Test fun `a highlight deleted while it was being posted comes off Hardcover`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":900,"errors":null}}}"""
        answers += "delete_reading_journal(" to """{"data":{"delete_reading_journal":{"id":900}}}"""
        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.1, text = "One")
        onRequest = { q -> if ("insert_reading_journal(" in q) annotations.delete(id) }
        repo.pushAll()
        onRequest = {}
        assertEquals(setOf(900L), credentials.journalDeletes())
        repo.pushAll()
        assertEquals("900", calls("delete_reading_journal(").single().second["id"]!!.jsonPrimitive.content)
        assertTrue(credentials.journalDeletes().isEmpty())
    }

    @Test fun `a highlight deleted before its turn in a sync isn't posted`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":900,"errors":null}}}"""
        annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.1, text = "One")
        val second = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Two")
        onRequest = { q -> if ("insert_reading_journal(" in q) annotations.delete(second) }
        repo.pushAll()
        assertEquals(1, calls("insert_reading_journal(").size)
        assertTrue(credentials.journalDeletes().isEmpty())
    }

    @Test fun `a sync cancelled mid-post records the entry, so it isn't posted twice`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":77,"errors":null}}}"""
        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.1, text = "One")
        var job: kotlinx.coroutines.Job? = null
        onRequest = { q -> if ("insert_reading_journal(" in q) job?.cancel() }
        job = launch { repo.pushAll() }
        job.join()
        onRequest = {}
        assertEquals(77L, db.annotationDao().get(id)!!.journalId)
        repo.pushAll()
        assertEquals(1, calls("insert_reading_journal(").size)
    }

    @Test fun `one entry Hardcover refuses doesn't hold up the others`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":null,"errors":["Entry is invalid"]}}}"""
        val first = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.1, text = "Bad")
        val second = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Good")
        var n = 0
        onRequest = { q ->
            if ("insert_reading_journal(" in q && ++n == 2) {
                answers.add(0, "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":42,"errors":null}}}""")
            }
        }
        repo.pushAll()
        assertTrue(db.annotationDao().get(first)!!.journalPending)
        assertEquals(42L, db.annotationDao().get(second)!!.journalId)
        assertTrue(db.trackerLinkDao().get("a", "item", "Hardcover")!!.lastError.orEmpty().startsWith("Journal not updated"))
    }

    @Test fun `an edit Hardcover didn't apply stays queued`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":501,"errors":null}}}"""
        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Quote")
        repo.pushAll()
        // The entry was deleted on hardcover.app: the update answers with nothing.
        answers += "update_reading_journal(" to """{"data":{"update_reading_journal":null}}"""
        annotations.update(db.annotationDao().get(id)!!.copy(note = "Thoughts"))
        repo.pushAll()
        assertTrue(db.annotationDao().get(id)!!.journalPending)
    }

    @Test fun `changing only a highlight's colour doesn't update the journal`() = runTest {
        connect()
        linkBook()
        credentials.setJournalMode(JournalMode.Always)
        answers += "insert_reading_journal(" to """{"data":{"insert_reading_journal":{"id":501,"errors":null}}}"""
        val id = annotations.add("a", "item", AnnotationType.Highlight, "{}", 0.2, text = "Quote")
        repo.pushAll()
        annotations.update(db.annotationDao().get(id)!!.copy(color = 0x00FF00))
        val saved = db.annotationDao().get(id)!!
        assertEquals(0x00FF00, saved.color)
        assertEquals(501L, saved.journalId)
        assertFalse(saved.journalPending)
    }

    @Test fun `stats are per account and only count this year`() = runTest {
        connect()
        val year = java.time.LocalDate.now().year
        answers += "query YearReads" to """{"data":{"user_book_reads":[]}}"""
        answers += "query Shelf" to """{"data":{"user_books":[]}}"""
        service.stats()
        val vars = calls("query YearReads").single().second
        assertEquals("$year-01-01", vars["from"]!!.jsonPrimitive.content)
        assertEquals("${year + 1}-01-01", vars["to"]!!.jsonPrimitive.content)
        service.stats()
        assertEquals(1, calls("query YearReads").size) // cached
        credentials.setHardcover(OAuthTokens("token", null, expiresAt = Long.MAX_VALUE, userId = 8, username = "other", apiToken = true))
        service.stats()
        assertEquals(2, calls("query YearReads").size)
        assertEquals("8", calls("query YearReads").last().second["u"]!!.jsonPrimitive.content)
    }
}

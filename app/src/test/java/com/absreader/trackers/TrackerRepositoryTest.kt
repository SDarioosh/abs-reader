package com.absreader.trackers

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.absreader.data.db.AppDatabase
import com.absreader.data.db.BookEntity
import com.absreader.data.secure.TokenCipher
import com.absreader.trackers.hardcover.HardcoverAuth
import com.absreader.trackers.hardcover.HardcoverTracker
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TrackerRepositoryTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private lateinit var db: AppDatabase
    private lateinit var credentials: TrackerCredentials

    private class CountingTracker(var result: List<TrackerBook> = emptyList(), var fail: Boolean = false) : Tracker {
        var searches = 0
        override val id = TrackerId.Hardcover
        override suspend fun isConnected() = true
        override suspend fun accountName() = "me"
        override suspend fun search(query: String): List<TrackerBook> {
            searches++
            if (fail) throw TrackerException.Network(id, java.io.IOException("offline"))
            return result
        }
        override suspend fun findByIsbn(isbn: String): TrackerBook? = null
        override suspend fun push(book: TrackerBook, status: ReadingStatus, progress: Double, previous: PushResult) = previous
        override suspend fun disconnect() = Unit
    }

    @Before fun setUp() {
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, Configuration.Builder().setExecutor(java.util.concurrent.Executors.newSingleThreadExecutor()).build())
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        credentials = TrackerCredentials(context, TokenCipher { key }, json)
    }

    @After fun tearDown() = db.close()

    private fun repo(tracker: Tracker) = TrackerRepository(
        listOf(tracker), db.trackerLinkDao(), db.bookDao(), db.progressDao(), credentials, TrackerSyncScheduler(context),
    )

    @Test fun `a search that found nothing isn't repeated on every open`() = runTest {
        db.bookDao().upsert(BookEntity("a", "obscure", "lib", "Obscure Pamphlet", "Nobody", null, null, "epub"))
        val tracker = CountingTracker()
        val repo = repo(tracker)
        repo.autoMatch("a", "obscure", now = 1_000)
        repo.autoMatch("a", "obscure", now = 2_000)
        repo.autoMatch("a", "obscure", now = 3_000)
        assertEquals(1, tracker.searches)
        // After the retry window it searches again.
        repo.autoMatch("a", "obscure", now = 1_000 + repo.retryMissAfterMs + 1)
        assertEquals(2, tracker.searches)
    }

    @Test fun `failed searches are retried next time`() = runTest {
        db.bookDao().upsert(BookEntity("a", "b", "lib", "Dune", "Frank Herbert", null, null, "epub"))
        val tracker = CountingTracker(fail = true)
        val repo = repo(tracker)
        repo.autoMatch("a", "b", now = 1_000)
        tracker.fail = false
        tracker.result = listOf(TrackerBook("42", "Dune", "Frank Herbert"))
        repo.autoMatch("a", "b", now = 2_000)
        assertEquals(2, tracker.searches)
        assertEquals("42", db.trackerLinkDao().get("a", "b", TrackerId.Hardcover.name)?.remoteBookId)
    }

    @Test fun `hardcover edition with a single page doesn't break every push`() = runTest {
        credentials.setHardcover(OAuthTokens("token", "refresh", expiresAt = Long.MAX_VALUE, userId = 7, username = "me"))
        val queries = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            val body = (request.body as TextContent).text
            queries += body
            val data = when {
                "user_books(" in body ->
                    """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[{"id":9,"progress_pages":1,"edition":{"pages":1}}]}]}}"""
                else -> """{"data":{}}"""
            }
            respond(data, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
        val tracker = HardcoverTracker(http, json, HardcoverAuth(http, credentials), credentials)
        val result = tracker.push(TrackerBook("100", "Pamphlet", pages = 1), ReadingStatus.Reading, 0.5, PushResult())
        assertEquals("5", result.userBookId)
        assertTrue(queries.none { "update_user_book_read" in it })
    }

    @Test fun `hardcover user id is looked up when sign-in couldn't`() = runTest {
        credentials.setHardcover(OAuthTokens("token", "refresh", expiresAt = Long.MAX_VALUE, userId = null))
        val http = HttpClient(MockEngine { request ->
            val body = (request.body as TextContent).text
            val data = when {
                "me {" in body -> """{"data":{"me":[{"id":7,"username":"reader"}]}}"""
                "user_books(" in body -> """{"data":{"user_books":[{"id":5,"status_id":2,"user_book_reads":[]}]}}"""
                else -> """{"data":{"insert_user_book_read":{"id":11}}}"""
            }
            respond(data, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
        val tracker = HardcoverTracker(http, json, HardcoverAuth(http, credentials), credentials)
        val result = tracker.push(TrackerBook("100", "Book", pages = 300), ReadingStatus.Reading, 0.5, PushResult())
        assertEquals("11", result.readId)
        assertEquals(7, credentials.hardcover()?.userId)
    }

    @Test fun `hardcover outage is retried, not reported as a parse error`() = runTest {
        credentials.setHardcover(OAuthTokens("token", "refresh", expiresAt = Long.MAX_VALUE, userId = 7))
        val http = HttpClient(MockEngine { respond("<html>502 Bad Gateway</html>", HttpStatusCode.BadGateway) }) { expectSuccess = false }
        val tracker = HardcoverTracker(http, json, HardcoverAuth(http, credentials), credentials)
        val error = runCatching { tracker.push(TrackerBook("100", "Book", pages = 300), ReadingStatus.Reading, 0.5, PushResult()) }.exceptionOrNull()
        assertTrue("got $error", error is TrackerException.Network)
    }
}

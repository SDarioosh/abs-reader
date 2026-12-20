package com.absreader.sync.abs

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AbsClientTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")

    private class MemoryTokens(var access: String?, var refresh: String?) : AbsTokenStore {
        override suspend fun accessToken() = access
        override suspend fun refreshToken() = refresh
        override suspend fun updateTokens(accessToken: String, refreshToken: String?) {
            access = accessToken
            refresh = refreshToken
        }
    }

    private fun client(engine: MockEngine) = HttpClient(engine) {
        install(ContentNegotiation) { json(json) }
        expectSuccess = false
    }

    @Test fun `normalizes server urls`() {
        assertEquals("https://abs.example.com", AbsClient.normalizeServerUrl(" abs.example.com/ "))
        assertEquals("http://192.168.1.5:13378", AbsClient.normalizeServerUrl("http://192.168.1.5:13378//"))
    }

    @Test fun `login asks for refresh tokens and parses both token styles`() = runTest {
        val engine = MockEngine { request ->
            assertEquals("/login", request.url.encodedPath)
            assertEquals("true", request.headers["x-return-tokens"])
            respond(
                """{"user":{"id":"u1","username":"sam","token":"legacy","accessToken":"jwt","refreshToken":"r1",
                   "mediaProgress":[]},"userDefaultLibraryId":"lib1","serverSettings":{"version":"2.30.0"}}""",
                HttpStatusCode.OK, jsonHeaders,
            )
        }
        val response = AbsClient.login(client(engine), "https://abs.test", "sam", "pw")
        assertEquals("jwt", response.user.accessToken)
        assertEquals("r1", response.user.refreshToken)
        assertEquals("lib1", response.userDefaultLibraryId)
    }

    @Test fun `refreshes once on 401 and retries`() = runTest {
        val tokens = MemoryTokens("old", "refresh-1")
        var libraryCalls = 0
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/libraries" -> {
                    libraryCalls++
                    if (request.headers[HttpHeaders.Authorization] == "Bearer new") {
                        respond("""{"libraries":[{"id":"b","name":"Books","displayOrder":2},{"id":"a","name":"Comics","displayOrder":1}]}""", HttpStatusCode.OK, jsonHeaders)
                    } else {
                        respond("Unauthorized", HttpStatusCode.Unauthorized)
                    }
                }
                "/auth/refresh" -> {
                    assertEquals("refresh-1", request.headers["x-refresh-token"])
                    respond("""{"user":{"id":"u","username":"s","accessToken":"new","refreshToken":"refresh-2"}}""", HttpStatusCode.OK, jsonHeaders)
                }
                else -> error("unexpected ${request.url}")
            }
        }
        val libs = AbsClient("https://abs.test", client(engine), tokens).libraries()
        assertEquals(listOf("a", "b"), libs.map { it.id })
        assertEquals(2, libraryCalls)
        assertEquals("new", tokens.access)
        assertEquals("refresh-2", tokens.refresh)
    }

    /** Libraries return 401 until called with "Bearer new"; refresh answers with [refresh]. */
    private fun refreshEngine(refresh: suspend () -> Pair<String, HttpStatusCode>) = MockEngine { request ->
        when (request.url.encodedPath) {
            "/api/libraries" ->
                if (request.headers[HttpHeaders.Authorization] == "Bearer new") respond("""{"libraries":[]}""", HttpStatusCode.OK, jsonHeaders)
                else respond("Unauthorized", HttpStatusCode.Unauthorized)
            "/auth/refresh" -> refresh().let { (body, status) -> respond(body, status, jsonHeaders) }
            else -> error("unexpected ${request.url}")
        }
    }

    @Test(expected = AbsException.Unauthorized::class)
    fun `rejected refresh token surfaces unauthorized`() = runTest {
        val engine = refreshEngine { """{"error":"Invalid refresh token"}""" to HttpStatusCode.Unauthorized }
        AbsClient("https://abs.test", client(engine), MemoryTokens("old", "refresh-1")).libraries()
    }

    @Test fun `rejected refresh reports the session expired`() = runTest {
        val engine = refreshEngine { "{}" to HttpStatusCode.Unauthorized }
        val states = mutableListOf<Boolean>()
        val error = runCatching {
            AbsClient("https://abs.test", client(engine), MemoryTokens("old", "refresh-1"), onSessionState = { states += it }).libraries()
        }.exceptionOrNull()
        assertTrue("expected Unauthorized, got $error", error is AbsException.Unauthorized)
        assertEquals(listOf(false), states)
    }

    @Test fun `successful refresh reports the session valid`() = runTest {
        val engine = refreshEngine { """{"user":{"id":"u","username":"s","accessToken":"new","refreshToken":"refresh-2"}}""" to HttpStatusCode.OK }
        val states = mutableListOf<Boolean>()
        AbsClient("https://abs.test", client(engine), MemoryTokens("old", "refresh-1"), onSessionState = { states += it }).libraries()
        assertEquals(listOf(true), states)
    }

    @Test fun `missing token and legacy token report the session expired`() = runTest {
        val states = mutableListOf<Boolean>()
        val engine = MockEngine { respond("no", HttpStatusCode.Unauthorized) }
        runCatching { AbsClient("https://abs.test", client(engine), MemoryTokens(null, null), onSessionState = { states += it }).libraries() }
        runCatching { AbsClient("https://abs.test", client(engine), MemoryTokens("legacy", null), onSessionState = { states += it }).libraries() }
        assertEquals(listOf(false, false), states)
    }

    @Test fun `server error while refreshing leaves the session state alone`() = runTest {
        val engine = refreshEngine { "Bad Gateway" to HttpStatusCode.BadGateway }
        val states = mutableListOf<Boolean>()
        runCatching { AbsClient("https://abs.test", client(engine), MemoryTokens("old", "refresh-1"), onSessionState = { states += it }).libraries() }
        assertEquals(emptyList<Boolean>(), states)
    }

    @Test fun `server error while refreshing is not reported as an expired session`() = runTest {
        val engine = refreshEngine { "Bad Gateway" to HttpStatusCode.BadGateway }
        val tokens = MemoryTokens("old", "refresh-1")
        val error = runCatching { AbsClient("https://abs.test", client(engine), tokens).libraries() }.exceptionOrNull()
        assertTrue("expected Http, got $error", error is AbsException.Http && error.status == 502)
        assertEquals("refresh-1", tokens.refresh)
    }

    @Test fun `refreshed tokens are saved even if the caller is cancelled mid-refresh`() = runTest {
        val refreshStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val engine = refreshEngine {
            refreshStarted.complete(Unit)
            release.await()
            """{"user":{"id":"u","username":"s","accessToken":"new","refreshToken":"refresh-2"}}""" to HttpStatusCode.OK
        }
        val tokens = MemoryTokens("old", "refresh-1")
        val job = launch { AbsClient("https://abs.test", client(engine), tokens).libraries() }
        refreshStarted.await()
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals("new", tokens.access)
        assertEquals("refresh-2", tokens.refresh)
    }

    @Test fun `reports the server's Date header for clock skew`() = runTest {
        val engine = MockEngine {
            respond("""{"libraries":[]}""", HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType to listOf("application/json"), HttpHeaders.Date to listOf("Sun, 06 Nov 1994 08:49:37 GMT")))
        }
        var seen: String? = null
        var at = 0L
        AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)) { date, localMs -> seen = date; at = localMs }.libraries()
        assertEquals("Sun, 06 Nov 1994 08:49:37 GMT", seen)
        assertTrue(at > 0)
    }

    @Test(expected = AbsException.Unauthorized::class)
    fun `legacy token without refresh surfaces unauthorized`() = runTest {
        val engine = MockEngine { respond("no", HttpStatusCode.Unauthorized) }
        AbsClient("https://abs.test", client(engine), MemoryTokens("legacy", null)).libraries()
    }

    @Test fun `items request filters to ebooks`() = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/libraries/lib1/items", request.url.encodedPath)
            assertEquals("ebooks.ZWJvb2s=", request.url.parameters["filter"])
            assertEquals("1", request.url.parameters["minified"])
            assertEquals("2", request.url.parameters["page"])
            respond(
                """{"results":[{"id":"i1","libraryId":"lib1","media":{"metadata":{"title":"Dune","authorName":"Frank Herbert",
                   "seriesName":"Dune #1"},"ebookFormat":"epub"}}],"total":101,"limit":50,"page":2}""",
                HttpStatusCode.OK, jsonHeaders,
            )
        }
        val page = AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)).libraryItems("lib1", page = 2)
        assertEquals(101, page.total)
        val item = page.results.single()
        assertEquals("epub", item.media.resolvedEbookFormat)
        assertEquals("Dune #1", item.media.metadata.displaySeries)
    }

    @Test fun `missing progress returns null`() = runTest {
        val engine = MockEngine { respond("Not found", HttpStatusCode.NotFound) }
        assertNull(AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)).progress("x"))
    }

    @Test fun `progress update sends ebook fields`() = runTest {
        var body = ""
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Patch, request.method)
            assertEquals("/api/me/progress/item1", request.url.encodedPath)
            body = String((request.body as OutgoingContent.ByteArrayContent).bytes())
            respond("", HttpStatusCode.OK)
        }
        AbsClient("https://abs.test", client(engine), MemoryTokens("t", null))
            .updateProgress("item1", AbsProgressUpdate("epubcfi(/6/4!/4)", 0.25, false))
        val sent = json.parseToJsonElement(body).toString()
        assertTrue(sent, sent.contains("\"ebookLocation\":\"epubcfi(/6/4!/4)\""))
        assertTrue(sent, sent.contains("\"ebookProgress\":0.25"))
        assertTrue(sent, sent.contains("\"isFinished\":false"))
    }

    @Test fun `download writes file atomically`() = runTest {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val engine = MockEngine {
            respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, bytes.size.toString()))
        }
        val dir = Files.createTempDirectory("abs").toFile()
        val dest = File(dir, "book.epub")
        var last = 0L
        AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)).downloadEbook("i", dest) { read, _ -> last = read }
        assertEquals(bytes.size.toLong(), dest.length())
        assertEquals(bytes.size.toLong(), last)
        assertTrue(!File(dir, "book.epub.part").exists())
    }

    @Test fun `failed download leaves no partial file`() = runTest {
        val bytes = ByteArray(500_000)
        val engine = MockEngine { respond(bytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, bytes.size.toString())) }
        val dir = Files.createTempDirectory("abs").toFile()
        val dest = File(dir, "book.epub")
        // The connection drops after part of the body has been written. Raised from the progress
        // callback so the failure point is deterministic (a channel cancelled from another
        // coroutine was sometimes seen as a cancellation instead of an I/O error).
        val error = runCatching {
            AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)).downloadEbook("i", dest) { read, _ ->
                if (read >= 100_000) throw java.io.IOException("connection reset")
            }
        }.exceptionOrNull()
        assertTrue("got $error", error is AbsException.Network)
        assertTrue(File(dir, "book.epub.part").let { !it.exists() })
        assertTrue(!dest.exists())
    }

    @Test fun `unwritable destination is a storage error, not a network error`() = runTest {
        val engine = MockEngine { respond(ByteArray(10), HttpStatusCode.OK) }
        val dir = Files.createTempDirectory("abs").toFile()
        // A directory where the temp file should go makes opening it fail like a full disk would.
        File(dir, "book.epub.part").mkdirs()
        File(dir, "book.epub.part/x").writeText("x")
        val error = runCatching {
            AbsClient("https://abs.test", client(engine), MemoryTokens("t", null)).downloadEbook("i", File(dir, "book.epub")) { _, _ -> }
        }.exceptionOrNull()
        assertTrue("got $error", error is AbsException.Storage)
    }
}

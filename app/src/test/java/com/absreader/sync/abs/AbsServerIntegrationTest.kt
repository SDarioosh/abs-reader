package com.absreader.sync.abs

import com.absreader.data.db.ProgressEntity
import com.absreader.sync.ProgressMerge
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/**
 * Runs against a real Audiobookshelf server with at least one EPUB in a book library.
 * Skipped unless ABS_TEST_URL, ABS_TEST_USER and ABS_TEST_PASSWORD are set.
 */
class AbsServerIntegrationTest {
    private val url = System.getenv("ABS_TEST_URL")
    private val user = System.getenv("ABS_TEST_USER")
    private val password = System.getenv("ABS_TEST_PASSWORD")

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; encodeDefaults = true }
    private val http = HttpClient(OkHttp) {
        install(ContentNegotiation) { json(json) }
        expectSuccess = false
    }

    private class MemoryTokens(var access: String?, var refresh: String?) : AbsTokenStore {
        override suspend fun accessToken() = access
        override suspend fun refreshToken() = refresh
        override suspend fun updateTokens(accessToken: String, refreshToken: String?) {
            access = accessToken
            refresh = refreshToken
        }
    }

    @Before fun requireServer() = assumeTrue("ABS_TEST_URL not set", url != null && user != null && password != null)

    private suspend fun signIn(): Pair<AbsClient, MemoryTokens> {
        val baseUrl = AbsClient.normalizeServerUrl(url!!)
        assertTrue(AbsClient.status(http, baseUrl).isInit)
        val login = AbsClient.login(http, baseUrl, user!!, password!!)
        val tokens = MemoryTokens(login.user.accessToken ?: login.user.token, login.user.refreshToken)
        return AbsClient(baseUrl, http, tokens) to tokens
    }

    private suspend fun firstEbook(client: AbsClient): AbsLibraryItem {
        val library = client.libraries().first { it.mediaType == "book" }
        val page = client.libraryItems(library.id, 0)
        assertTrue("library has no ebooks", page.total > 0)
        return page.results.first { it.media.resolvedEbookFormat == "epub" }
    }

    @Test fun `browse, search and fetch item details`() = runTest {
        val (client, _) = signIn()
        val item = firstEbook(client)
        val expanded = client.item(item.id)
        assertEquals("epub", expanded.media.ebookFile?.ebookFormat)
        val title = item.media.metadata.title!!
        val found = client.search(item.libraryId, title.split(' ').first())
        assertTrue(found.any { it.id == item.id })
        assertTrue(client.authors(item.libraryId).isNotEmpty())
    }

    @Test fun `downloads a valid epub`() = runTest {
        val (client, _) = signIn()
        val item = firstEbook(client)
        val dest = File(Files.createTempDirectory("abs").toFile(), "book.epub")
        client.downloadEbook(item.id, dest) { _, _ -> }
        ZipFile(dest).use { zip -> assertNotNull(zip.getEntry("META-INF/container.xml")) }
    }

    @Test fun `progress round trips and the server echo keeps our locator`() = runTest {
        val (client, _) = signIn()
        val item = firstEbook(client)
        val cfi = EbookLocationCodec.buildCfi(2, "/4/2/6")
        val pushedAt = System.currentTimeMillis()
        client.updateProgress(item.id, AbsProgressUpdate(cfi, 0.4321, false))

        val remote = client.progress(item.id)!!
        assertEquals(cfi, remote.ebookLocation)
        assertEquals(0.4321, remote.ebookProgress!!, 1e-6)
        assertTrue(client.me().mediaProgress.any { it.libraryItemId == item.id && it.ebookLocation == cfi })

        val local = ProgressEntity("a", item.id, "{}", 0.4321, cfi, false, pushedAt, pushedAt, dirty = false)
        assertEquals(ProgressMerge.Decision.AcknowledgeOnly, ProgressMerge.decide(local, remote.copy(lastUpdate = pushedAt + 5)))
    }

    @Test fun `live socket delivers progress changes from other devices`() = runTest {
        val (client, tokens) = signIn()
        val item = firstEbook(client)
        val authenticated = java.util.concurrent.CountDownLatch(1)
        val received = java.util.concurrent.LinkedBlockingQueue<AbsMediaProgress>()
        val socket = AbsSocket(
            AbsClient.normalizeServerUrl(url!!), okhttp3.OkHttpClient(), json,
            token = { tokens.access },
            listener = object : AbsSocket.Listener {
                override fun onAuthenticated() = authenticated.countDown()
                override fun onAuthFailed() = Unit
                override fun onProgress(progress: List<AbsMediaProgress>) { received.addAll(progress) }
                override fun onDisconnected() = Unit
                override fun onError(message: String) { println("socket error: $message") }
            },
        )
        try {
            socket.connect()
            assertTrue("socket didn't authenticate", authenticated.await(15, java.util.concurrent.TimeUnit.SECONDS))
            val cfi = EbookLocationCodec.buildCfi(3)
            client.updateProgress(item.id, AbsProgressUpdate(cfi, 0.6789, false))
            val event = generateSequence { received.poll(15, java.util.concurrent.TimeUnit.SECONDS) }
                .first { it.libraryItemId == item.id && it.ebookLocation == cfi }
            assertEquals(0.6789, event.ebookProgress!!, 1e-6)
        } finally {
            socket.close()
        }
    }

    @Test fun `server clock estimate from Date headers lets the push echo be acknowledged`() = runTest {
        val (_, tokens) = signIn()
        val clock = com.absreader.sync.ClockOffsets(object : com.absreader.sync.ClockOffsets.Storage {
            override fun load(server: String): Long? = null
            override fun save(server: String, offsetMs: Long) = Unit
        })
        val base = AbsClient.normalizeServerUrl(url!!)
        val client = AbsClient(base, http, tokens) { date, localMs -> clock.recordDateHeader(base, date, localMs) }
        val item = firstEbook(client)
        val sentAt = System.currentTimeMillis()
        client.updateProgress(item.id, AbsProgressUpdate(EbookLocationCodec.buildCfi(2), 0.4321, false))
        val stored = com.absreader.sync.ProgressMerge.pushedRemoteUpdatedAt(clock.toServer(base, sentAt), 0)
        val echo = client.progress(item.id)!!
        // The server's lastUpdate for our write must be newer than what we store after pushing,
        // or its echo would be ignored; and not by much, or other devices' saves could be skipped.
        assertTrue("lastUpdate ${echo.lastUpdate} <= stored $stored", echo.lastUpdate > stored)
        assertTrue("estimate off by ${echo.lastUpdate - stored} ms", echo.lastUpdate - stored < 5_000)
    }

    @Test fun `socket rejects a bad token`() = runTest {
        val failed = java.util.concurrent.CountDownLatch(1)
        val socket = AbsSocket(
            AbsClient.normalizeServerUrl(url!!), okhttp3.OkHttpClient(), json,
            token = { "not-a-token" },
            listener = object : AbsSocket.Listener {
                override fun onAuthenticated() = Unit
                override fun onAuthFailed() = failed.countDown()
                override fun onProgress(progress: List<AbsMediaProgress>) = Unit
                override fun onDisconnected() = Unit
            },
        )
        try {
            socket.connect()
            assertTrue("expected auth_failed", failed.await(15, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            socket.close()
        }
    }

    @Test fun `expired access token is refreshed`() = runTest {
        val (_, tokens) = signIn()
        assumeTrue("server didn't issue a refresh token (ABS < 2.26)", tokens.refresh != null)
        val stale = MemoryTokens("not-a-valid-token", tokens.refresh)
        val client = AbsClient(AbsClient.normalizeServerUrl(url!!), http, stale)
        assertTrue(client.libraries().isNotEmpty())
        assertTrue(stale.access != "not-a-valid-token")
    }
}

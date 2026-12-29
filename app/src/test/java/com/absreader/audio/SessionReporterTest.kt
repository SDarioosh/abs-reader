package com.absreader.audio

import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsTokenStore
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SessionReporterTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    private object Tokens : AbsTokenStore {
        override suspend fun accessToken() = "t"
        override suspend fun refreshToken() = null
        override suspend fun updateTokens(accessToken: String, refreshToken: String?) = Unit
    }

    private enum class Fault { None, LostRequest, LostAnswer }

    /** Adds up the time it's sent, like the server. */
    private var total = 0.0
    private var fault = Fault.None
    private var readable = true
    private var reads = 0

    private val engine = MockEngine { request ->
        if (request.method == HttpMethod.Get) {
            reads++
            if (!readable) throw IOException("offline")
            return@MockEngine respond(
                """{"id":"s","libraryItemId":"i","timeListening":$total}""", HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        if (fault == Fault.LostRequest) throw IOException("no route")
        total += json.parseToJsonElement((request.body as TextContent).text).jsonObject["timeListened"]!!.jsonPrimitive.double
        if (fault == Fault.LostAnswer) throw IOException("timeout")
        respond("OK", HttpStatusCode.OK)
    }
    private val http = HttpClient(engine) { install(ContentNegotiation) { json(json) }; expectSuccess = false }
    private val reporter = SessionReporter(AbsClient("https://abs.test", http, Tokens), "s")

    private suspend fun fails(block: suspend () -> Unit) =
        assertTrue(runCatching { block() }.exceptionOrNull() is AbsException.Network)

    @Test fun `time in a report whose answer was lost is counted once`() = runTest {
        reporter.sync(15.0, 15_000, 100.0)
        fault = Fault.LostAnswer
        fails { reporter.sync(30.0, 15_000, 100.0) }
        fault = Fault.None
        // The caller still has those 15 s, and one more.
        reporter.sync(31.0, 16_000, 100.0)
        assertEquals(31.0, total, 0.01)
        assertEquals(1, reads)
        reporter.close(35.0, 4_000, 100.0)
        assertEquals(35.0, total, 0.01)
        assertEquals(1, reads)
    }

    @Test fun `time in a report that never arrived is sent again`() = runTest {
        fault = Fault.LostRequest
        fails { reporter.sync(15.0, 15_000, 100.0) }
        fault = Fault.None
        reporter.sync(16.0, 16_000, 100.0)
        assertEquals(16.0, total, 0.01)
    }

    @Test fun `several lost answers in a row are each counted once`() = runTest {
        fault = Fault.LostAnswer
        fails { reporter.sync(15.0, 15_000, 100.0) }
        fails { reporter.sync(30.0, 30_000, 100.0) }
        fault = Fault.LostRequest
        fails { reporter.sync(45.0, 45_000, 100.0) }
        fault = Fault.None
        reporter.close(50.0, 50_000, 100.0)
        assertEquals(50.0, total, 0.01)
    }

    @Test fun `nothing is sent while the server's total can't be read`() = runTest {
        fault = Fault.LostAnswer
        fails { reporter.sync(15.0, 15_000, 100.0) }
        fault = Fault.None
        readable = false
        fails { reporter.sync(16.0, 16_000, 100.0) }
        assertEquals(15.0, total, 0.01)
        readable = true
        reporter.sync(17.0, 17_000, 100.0)
        assertEquals(17.0, total, 0.01)
    }
}

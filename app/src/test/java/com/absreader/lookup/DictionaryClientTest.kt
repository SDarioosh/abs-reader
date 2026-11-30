package com.absreader.lookup

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryClientTest {
    @Test fun `normalizes selections`() {
        assertEquals("melange", DictionaryClient.normalize("  Melange, "))
        assertEquals("paul", DictionaryClient.normalize("Paul's"))
        assertEquals("spice must flow", DictionaryClient.normalize("“spice must flow”"))
        assertNull(DictionaryClient.normalize("this is far too long a selection to define"))
        assertNull(DictionaryClient.normalize("..."))
    }

    private fun client(status: HttpStatusCode, body: String, check: (String) -> Unit = {}) = DictionaryClient(
        HttpClient(MockEngine { request ->
            check(request.url.toString())
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            expectSuccess = false
        }
    )

    @Test fun `parses definitions`() = runTest {
        val result = client(
            HttpStatusCode.OK,
            """[{"word":"melange","phonetic":"/meɪˈlɑːnʒ/","meanings":[{"partOfSpeech":"noun",
               "definitions":[{"definition":"A mixture.","example":"a melange of styles"}]}]}]""",
        ) { url -> assertTrue(url, url.endsWith("/entries/en/melange")) }.lookup("Melange.", "en")
        val found = result as LookupResult.Found
        assertEquals("A mixture.", found.entries.single().meanings.single().definitions.single().definition)
    }

    @Test fun `not found and unsupported language`() = runTest {
        assertEquals(LookupResult.NotFound, client(HttpStatusCode.NotFound, "{}").lookup("zzzq", "en"))
        assertEquals(LookupResult.Unsupported, client(HttpStatusCode.OK, "[]").lookup("bonjour", "fr"))
    }
}

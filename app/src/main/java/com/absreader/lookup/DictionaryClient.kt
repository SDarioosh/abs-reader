package com.absreader.lookup

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class DictionaryEntry(
    val word: String,
    val phonetic: String? = null,
    val meanings: List<Meaning> = emptyList(),
)

@Serializable
data class Meaning(val partOfSpeech: String? = null, val definitions: List<Definition> = emptyList())

@Serializable
data class Definition(val definition: String, val example: String? = null)

sealed interface LookupResult {
    data class Found(val entries: List<DictionaryEntry>) : LookupResult
    data object NotFound : LookupResult
    /** Only English has a built-in dictionary; other languages go to installed apps. */
    data object Unsupported : LookupResult
    data class Failed(val message: String) : LookupResult
}

/**
 * Looks up English words with the free dictionaryapi.dev service. Only the selected word is sent,
 * and only when the reader asks for a definition.
 */
@Singleton
class DictionaryClient @Inject constructor(private val http: HttpClient) {

    suspend fun lookup(text: String, language: String?): LookupResult {
        val word = normalize(text) ?: return LookupResult.NotFound
        if (language != null && !language.startsWith("en", ignoreCase = true)) return LookupResult.Unsupported
        return try {
            val response = http.get("https://api.dictionaryapi.dev/api/v2/entries/en/${word.encodeURLPathPart()}")
            when {
                response.status == HttpStatusCode.NotFound -> LookupResult.NotFound
                !response.status.isSuccess() -> LookupResult.Failed("Dictionary unavailable (HTTP ${response.status.value}).")
                else -> LookupResult.Found(response.body())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LookupResult.Failed("Couldn't reach the dictionary. Check your connection.")
        }
    }

    companion object {
        /** Trims punctuation and possessives; rejects selections that aren't a single word or short phrase. */
        fun normalize(text: String): String? {
            val cleaned = text.trim()
                .trim { !it.isLetterOrDigit() }
                .removeSuffix("'s").removeSuffix("’s")
                .lowercase()
            if (cleaned.isEmpty() || cleaned.length > 40 || cleaned.split(Regex("\\s+")).size > 3) return null
            return cleaned
        }
    }
}

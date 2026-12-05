package com.absreader.trackers

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.absreader.data.secure.TokenCipher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.trackerStore by preferencesDataStore("trackers")

@Serializable
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String?,
    /** Epoch ms after which the access token is expired. */
    val expiresAt: Long,
    val userId: Int? = null,
    val username: String? = null,
    /** A personal API token pasted from Hardcover's settings, rather than an OAuth sign-in. */
    val apiToken: Boolean = false,
)

/** An OAuth sign-in waiting for the browser to come back. */
@Serializable
data class PendingOAuth(val state: String, val verifier: String, val startedAt: Long)

/** Tracker secrets, encrypted with the Keystore key, plus the per-tracker options. */
@Singleton
class TrackerCredentials @Inject constructor(
    @ApplicationContext context: Context,
    private val cipher: TokenCipher,
    private val json: Json,
) {
    private val store = context.trackerStore

    suspend fun hardcover(): OAuthTokens? = read(HARDCOVER)

    suspend fun setHardcover(tokens: OAuthTokens?) = write(HARDCOVER, tokens)

    suspend fun pendingOAuth(): PendingOAuth? = read(PENDING)

    suspend fun setPendingOAuth(pending: PendingOAuth?) = write(PENDING, pending)

    /** Drops what the retired Goodreads tracker stored. */
    suspend fun removeGoodreads() {
        store.edit { it.remove(GOODREADS) }
    }

    /** Emits whenever any tracker connects or disconnects. */
    val changes: Flow<Unit> = store.data.map { }

    val autoMatch: Flow<Boolean> = store.data.map { it[AUTO_MATCH] ?: true }

    suspend fun setAutoMatch(enabled: Boolean) {
        store.edit { it[AUTO_MATCH] = enabled }
    }

    /**
     * When auto-matching last found nothing for a book on a tracker, keyed `account|item|tracker`.
     * Kept in plain prefs (it's not secret) and pruned as entries expire.
     */
    suspend fun noMatchAt(key: String): Long? =
        store.data.first()[NO_MATCH]?.let { runCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }?.get(key)

    suspend fun setNoMatch(key: String, at: Long?, now: Long = System.currentTimeMillis(), keepMs: Long = 30L * 24 * 3600_000) {
        store.edit { prefs ->
            val map = prefs[NO_MATCH]?.let { runCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }.orEmpty()
                .filterValues { now - it < keepMs }.toMutableMap()
            if (at == null) map.remove(key) else map[key] = at
            prefs[NO_MATCH] = json.encodeToString(map)
        }
    }

    private suspend inline fun <reified T> read(key: androidx.datastore.preferences.core.Preferences.Key<String>): T? =
        store.data.first()[key]?.let { cipher.decryptOrNull(it)?.let { plain -> runCatching { json.decodeFromString<T>(plain) }.getOrNull() } }

    private suspend inline fun <reified T> write(key: androidx.datastore.preferences.core.Preferences.Key<String>, value: T?) {
        store.edit { prefs ->
            if (value == null) prefs.remove(key) else prefs[key] = cipher.encrypt(json.encodeToString(value))
        }
    }

    private companion object {
        val HARDCOVER = stringPreferencesKey("hardcover")
        /** Retired tracker; only kept to remove its stored session. */
        val GOODREADS = stringPreferencesKey("goodreads")
        val PENDING = stringPreferencesKey("pending_oauth")
        val AUTO_MATCH = booleanPreferencesKey("auto_match")
        val NO_MATCH = stringPreferencesKey("auto_match_misses")
    }
}

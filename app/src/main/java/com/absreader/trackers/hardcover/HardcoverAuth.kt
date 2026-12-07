package com.absreader.trackers.hardcover

import android.net.Uri
import com.absreader.BuildConfig
import com.absreader.trackers.OAuthTokens
import com.absreader.trackers.PendingOAuth
import com.absreader.trackers.TrackerCredentials
import com.absreader.trackers.TrackerException
import com.absreader.trackers.TrackerId
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.forms.submitForm
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long = 3600,
)

/**
 * Hardcover OAuth: authorization code flow with PKCE and a custom-scheme redirect, as Hardcover
 * requires for mobile apps (public client, no secret).
 */
@Singleton
class HardcoverAuth @Inject constructor(
    private val http: HttpClient,
    private val credentials: TrackerCredentials,
) {
    private val refreshLock = Mutex()

    val clientId: String = BuildConfig.HARDCOVER_CLIENT_ID
    val available: Boolean get() = clientId.isNotBlank()

    /** Builds the authorize URL and remembers the PKCE verifier until the browser returns. */
    suspend fun startSignIn(now: Long = System.currentTimeMillis()): Uri {
        val state = randomString(24)
        val verifier = randomString(32)
        credentials.setPendingOAuth(PendingOAuth(state, verifier, now))
        return Uri.parse(AUTHORIZE).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("scope", SCOPES)
            .build()
    }

    /** Handles the redirect. Returns tokens after checking state and issuer. */
    suspend fun completeSignIn(redirect: Uri): OAuthTokens {
        val pending = credentials.pendingOAuth() ?: throw TrackerException.Failed("Sign-in expired. Try again.")
        // Only a redirect carrying our state may consume the pending sign-in; any app can open
        // absreader://oauth/hardcover, and a stray one shouldn't cancel the real one.
        if (redirect.getQueryParameter("state") != pending.state) {
            throw TrackerException.Failed("Sign-in response didn't match. Try again.")
        }
        credentials.setPendingOAuth(null)
        redirect.getQueryParameter("error")?.let { error ->
            throw TrackerException.Failed(
                if (error == "access_denied") "Hardcover access wasn't allowed." else "Hardcover sign-in failed: $error",
            )
        }
        val code = redirect.getQueryParameter("code")
        if (code.isNullOrEmpty()) {
            throw TrackerException.Failed("Sign-in response didn't match. Try again.")
        }
        // RFC 9207: make sure the code came from Hardcover's authorization server.
        if (redirect.getQueryParameter("iss") != ISSUER) throw TrackerException.Failed("Sign-in response came from the wrong server.")
        val response = tokenRequest(
            Parameters.build {
                append("grant_type", "authorization_code")
                append("code", code)
                append("redirect_uri", REDIRECT_URI)
                append("code_verifier", pending.verifier)
                append("client_id", clientId)
            },
        ) ?: throw TrackerException.Failed("Hardcover didn't accept the sign-in. Try again.")
        return response.toTokens()
    }

    /**
     * A usable access token, refreshing it if it's about to expire. Pass the token Hardcover just
     * [rejected] to get a new one: if another request already replaced it (a refresh, or the user
     * reconnecting), that newer token is returned instead of refreshing again with a spent refresh
     * token or signing out a connection that works.
     */
    suspend fun accessToken(rejected: String? = null, now: () -> Long = System::currentTimeMillis): String =
        refreshLock.withLock {
            val tokens = credentials.hardcover() ?: throw TrackerException.NotConnected(TrackerId.Hardcover)
            if (rejected != null && tokens.accessToken != rejected) return tokens.accessToken
            val forceRefresh = rejected != null
            if (tokens.apiToken) {
                // A pasted API token can't be refreshed: once Hardcover rejects it, the user pastes a new one.
                if (forceRefresh) {
                    credentials.setHardcover(null)
                    throw TrackerException.NotConnected(TrackerId.Hardcover)
                }
                return tokens.accessToken
            }
            if (!forceRefresh && tokens.expiresAt - 60_000 > now()) return tokens.accessToken
            val refresh = tokens.refreshToken ?: throw TrackerException.NotConnected(TrackerId.Hardcover)
            val renewed = tokenRequest(
                Parameters.build {
                    append("grant_type", "refresh_token")
                    append("refresh_token", refresh)
                    append("client_id", clientId)
                },
            )
            if (renewed == null) {
                // The refresh token was rejected (revoked or expired): the user must reconnect.
                credentials.setHardcover(null)
                throw TrackerException.NotConnected(TrackerId.Hardcover)
            }
            val updated = renewed.toTokens(now()).copy(userId = tokens.userId, username = tokens.username)
            credentials.setHardcover(updated)
            updated.accessToken
        }

    suspend fun signOut() {
        val tokens = credentials.hardcover()
        credentials.setHardcover(null)
        // Revoke so the session doesn't linger on the user's authorized apps page. A pasted API
        // token is the user's own: they manage it on Hardcover.
        tokens?.takeUnless { it.apiToken }?.let {
            runCatching {
                http.submitForm(
                    REVOKE,
                    Parameters.build {
                        append("token", it.refreshToken ?: it.accessToken)
                        append("token_type_hint", if (it.refreshToken != null) "refresh_token" else "access_token")
                        append("client_id", clientId)
                    },
                )
            }
        }
    }

    private suspend fun tokenRequest(params: Parameters): TokenResponse? {
        val response = try {
            http.submitForm(TOKEN, params)
        } catch (e: java.io.IOException) {
            throw TrackerException.Network(TrackerId.Hardcover, e)
        }
        // A server error isn't a rejected grant: retry later rather than signing the user out.
        if (response.status.value >= 500 || response.status.value == 429) {
            throw TrackerException.Network(TrackerId.Hardcover, java.io.IOException("HTTP ${response.status.value}"))
        }
        return if (response.status.isSuccess()) runCatching { response.body<TokenResponse>() }.getOrNull() else null
    }

    private fun TokenResponse.toTokens(now: Long = System.currentTimeMillis()) =
        OAuthTokens(accessToken, refreshToken, now + expiresIn * 1000)

    companion object {
        /** Where users find their personal API token. */
        const val API_TOKEN_PAGE = "https://hardcover.app/account/api"

        /** Accepts a token pasted with or without the "Bearer " prefix Hardcover shows it with. */
        fun cleanApiToken(raw: String): String {
            var token = raw.trim().trim('"', '\'', '`').trim()
            token = token.replace(Regex("^authorization\\s*:\\s*", RegexOption.IGNORE_CASE), "")
            token = token.replace(Regex("^bearer(\\s+|$)", RegexOption.IGNORE_CASE), "")
            return token.trim('"', '\'', '`').filterNot { it.isWhitespace() }
        }

        const val AUTHORIZE = "https://hardcover.app/oauth2/authorize"
        const val TOKEN = "https://api.hardcover.app/oauth2/token"
        const val REVOKE = "https://api.hardcover.app/oauth2/revoke"
        const val ISSUER = "https://api.hardcover.app"
        const val REDIRECT_URI = "absreader://oauth/hardcover"
        /**
         * Profile, catalog lookups, the user's library (shelves, ratings, reads, journal), reviews,
         * lists and goals. Names are from Hardcover's published `scopes_supported`.
         */
        const val SCOPES = "read:me read:me:content read:catalog read:library write:library write:reviews " +
            "read:journal read:lists write:lists read:goals"

        private val random = SecureRandom()

        internal fun randomString(bytes: Int): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

        /** PKCE S256 challenge. */
        internal fun challenge(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
}

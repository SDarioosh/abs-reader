package com.absreader.sync.abs

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Base64

/** Where an account's tokens live; implemented by the account repository (encrypted at rest). */
interface AbsTokenStore {
    suspend fun accessToken(): String?
    suspend fun refreshToken(): String?
    suspend fun updateTokens(accessToken: String, refreshToken: String?)
}

/** Sort keys understood by `GET /api/libraries/:id/items`. */
enum class AbsSort(val key: String) {
    Title("media.metadata.title"),
    Author("media.metadata.authorName"),
    AddedAt("addedAt"),
    PublishedYear("media.metadata.publishedYear"),
}

/** Library filters. ABS encodes the value as `group.base64(value)`. */
sealed class AbsFilter(val group: String, val value: String) {
    data object HasEbook : AbsFilter("ebooks", "ebook")
    /** Audiobooks in one file. */
    data object SingleTrack : AbsFilter("tracks", "single")
    /** Audiobooks in several files. */
    data object MultiTrack : AbsFilter("tracks", "multi")
    class Series(id: String) : AbsFilter("series", id)
    class Author(id: String) : AbsFilter("authors", id)

    fun encode(): String = "$group." + Base64.getEncoder().encodeToString(value.toByteArray())
}

/**
 * Client for one Audiobookshelf account. Handles both legacy long-lived tokens and the
 * access/refresh token pair introduced in ABS 2.26.
 */
class AbsClient(
    val baseUrl: String,
    private val http: HttpClient,
    private val tokens: AbsTokenStore,
    /**
     * Told whether the session still works: false when the server rejected both the access token
     * and the refresh (the user has to sign in again), true after any request that went through.
     */
    private val onSessionState: ((valid: Boolean) -> Unit)? = null,
    /** Gets each response's `Date` header and the device time it arrived, to estimate clock skew. */
    private val onServerDate: ((dateHeader: String?, localMs: Long) -> Unit)? = null,
) {
    private val refreshMutex = Mutex()

    suspend fun libraries(): List<AbsLibrary> =
        authed<AbsLibrariesResponse> { method = HttpMethod.Get; path("/api/libraries") }
            .libraries.sortedBy { it.displayOrder }

    suspend fun libraryItems(
        libraryId: String,
        page: Int,
        limit: Int = 50,
        sort: AbsSort = AbsSort.Title,
        descending: Boolean = false,
        filter: AbsFilter? = AbsFilter.HasEbook,
    ): AbsItemsPage = authed {
        method = HttpMethod.Get
        path("/api/libraries/$libraryId/items")
        parameter("limit", limit)
        parameter("page", page)
        parameter("minified", 1)
        parameter("sort", sort.key)
        parameter("desc", if (descending) 1 else 0)
        filter?.let { parameter("filter", it.encode()) }
    }

    suspend fun search(libraryId: String, query: String, limit: Int = 25): List<AbsLibraryItem> =
        authed<AbsSearchResponse> {
            method = HttpMethod.Get
            path("/api/libraries/$libraryId/search")
            parameter("q", query)
            parameter("limit", limit)
        }.book.map { it.libraryItem }

    suspend fun series(libraryId: String, page: Int, limit: Int = 50): AbsSeriesPage = authed {
        method = HttpMethod.Get
        path("/api/libraries/$libraryId/series")
        parameter("limit", limit)
        parameter("page", page)
        parameter("minified", 1)
        parameter("sort", "name")
    }

    suspend fun authors(libraryId: String): List<AbsAuthor> =
        authed<AbsAuthorsResponse> { method = HttpMethod.Get; path("/api/libraries/$libraryId/authors") }
            .authors.sortedBy { it.name.lowercase() }

    suspend fun item(itemId: String): AbsLibraryItem = authed {
        method = HttpMethod.Get
        path("/api/items/$itemId")
        parameter("expanded", 1)
        parameter("include", "progress")
    }

    suspend fun me(): AbsMeResponse = authed { method = HttpMethod.Get; path("/api/me") }

    /** Returns null when the user has never opened the item. */
    suspend fun progress(itemId: String): AbsMediaProgress? = try {
        authed<AbsMediaProgress> { method = HttpMethod.Get; path("/api/me/progress/$itemId") }
    } catch (_: AbsException.NotFound) {
        null
    }

    suspend fun updateProgress(itemId: String, update: AbsProgressUpdate) {
        authed<Unit> {
            method = HttpMethod.Patch
            path("/api/me/progress/$itemId")
            contentType(ContentType.Application.Json)
            setBody(update)
        }
    }

    /** Saves an audiobook position without a playback session (offline listening caught up later). */
    suspend fun updateListening(itemId: String, update: AbsListeningUpdate) {
        authed<Unit> {
            method = HttpMethod.Patch
            path("/api/me/progress/$itemId")
            contentType(ContentType.Application.Json)
            setBody(update)
        }
    }

    /**
     * Opens a playback session for an audiobook. The server closes this device's older sessions
     * and answers with the tracks to stream and the position to start from.
     */
    suspend fun startPlayback(itemId: String, request: AbsPlayRequest): AbsPlaybackSession = authed {
        method = HttpMethod.Post
        path("/api/items/$itemId/play")
        contentType(ContentType.Application.Json)
        setBody(request)
    }

    /** Reports the position and time listened since the last sync; the server saves the progress. */
    suspend fun syncSession(sessionId: String, sync: AbsSessionSync) {
        authed<Unit> {
            method = HttpMethod.Post
            path("/api/session/$sessionId/sync")
            contentType(ContentType.Application.Json)
            setBody(sync)
        }
    }

    /** This user's session while it's open. Throws [AbsException.NotFound] once it's closed. */
    suspend fun openSession(sessionId: String): AbsPlaybackSession =
        authed { method = HttpMethod.Get; path("/api/session/$sessionId") }

    suspend fun closeSession(sessionId: String, sync: AbsSessionSync?) {
        authed<Unit> {
            method = HttpMethod.Post
            path("/api/session/$sessionId/close")
            if (sync != null) {
                contentType(ContentType.Application.Json)
                setBody(sync)
            }
        }
    }

    /**
     * Deletes a progress record, which returns the book to unread on every device. Takes the
     * record's own id ([AbsMediaProgress.id]), not the library item id.
     */
    suspend fun deleteProgress(progressId: String) {
        authed<Unit> { method = HttpMethod.Delete; path("/api/me/progress/$progressId") }
    }

    /** The user's bookmarks, all items; null when the server didn't send the list. */
    suspend fun bookmarks(): List<AbsBookmark>? = me().bookmarks

    /** Adds a bookmark; one already at that time is renamed instead (the server's rule). */
    suspend fun createBookmark(itemId: String, time: Double, title: String): AbsBookmark = authed {
        method = HttpMethod.Post
        path("/api/me/item/$itemId/bookmark")
        contentType(ContentType.Application.Json)
        setBody(AbsBookmarkRequest(time, title))
    }

    /** Renames the bookmark at [time]. Throws [AbsException.NotFound] when it's gone from the server. */
    suspend fun renameBookmark(itemId: String, time: Double, title: String) {
        authed<Unit> {
            method = HttpMethod.Patch
            path("/api/me/item/$itemId/bookmark")
            contentType(ContentType.Application.Json)
            setBody(AbsBookmarkRequest(time, title))
        }
    }

    /** Deletes the bookmark at [time]. Throws [AbsException.NotFound] when it's already gone. */
    suspend fun deleteBookmark(itemId: String, time: Double) {
        authed<Unit> { method = HttpMethod.Delete; path("/api/me/item/$itemId/bookmark/${bookmarkTimePath(time)}") }
    }

    fun coverUrl(itemId: String, width: Int = 400): String = "$baseUrl/api/items/$itemId/cover?width=$width"

    /**
     * Streams the item's primary ebook to [dest]. Writes to a temp file first so partial downloads
     * never look complete; the temp file is removed if the download fails or is cancelled.
     * Throws [AbsException.Storage] when the file can't be written (e.g. the disk is full).
     */
    suspend fun downloadEbook(itemId: String, dest: File, onProgress: (read: Long, total: Long) -> Unit) {
        val tmp = File(dest.parentFile, dest.name + ".part")
        try {
            withAuthRetry { token ->
                http.prepareGet("$baseUrl/api/items/$itemId/ebook") {
                    bearer(token)
                    timeout { requestTimeoutMillis = Long.MAX_VALUE }
                }.execute { response ->
                    if (!response.status.isSuccess()) return@execute response
                    val total = response.contentLength() ?: -1L
                    val channel = response.bodyAsChannel()
                    tmp.parentFile?.mkdirs()
                    val free = tmp.parentFile?.usableSpace ?: Long.MAX_VALUE
                    if (total > 0 && free in 0 until total + SPACE_MARGIN) throw AbsException.Storage(null)
                    storage { tmp.outputStream() }.use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var read = 0L
                        while (true) {
                            val n = channel.readAvailable(buffer, 0, buffer.size)
                            if (n == -1) break
                            if (n == 0) continue
                            storage { out.write(buffer, 0, n) }
                            read += n
                            onProgress(read, total)
                        }
                    }
                    response
                }
            }
            if (!tmp.renameTo(dest)) throw AbsException.Storage(IOException("Couldn't save the downloaded file."))
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    /** Local file errors aren't network errors: don't let [network] turn them into retries. */
    private inline fun <T> storage(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw AbsException.Storage(e)
    }

    // --- plumbing -------------------------------------------------------------------------

    private fun HttpRequestBuilder.path(path: String) {
        url(baseUrl + path)
    }

    private suspend inline fun <reified T> authed(crossinline block: HttpRequestBuilder.() -> Unit): T {
        val response = withAuthRetry { token ->
            http.request {
                block()
                bearer(token)
            }
        }
        return if (T::class == Unit::class) Unit as T else response.body()
    }

    /**
     * Runs [call] with the current access token. On 401 it refreshes once (ABS 2.26+) and retries.
     * Throws [AbsException] for non-2xx responses.
     */
    private suspend fun withAuthRetry(call: suspend (token: String) -> HttpResponse): HttpResponse {
        val token = tokens.accessToken() ?: sessionExpired()
        var response = network { call(token) }
        if (response.status == HttpStatusCode.Unauthorized && refresh(token)) {
            response = network { call(tokens.accessToken() ?: sessionExpired()) }
        }
        when {
            response.status == HttpStatusCode.Unauthorized -> onSessionState?.invoke(false)
            response.status.isSuccess() -> onSessionState?.invoke(true)
        }
        onServerDate?.let { callback ->
            val sent = response.requestTime.timestamp
            val received = response.responseTime.timestamp
            callback(response.headers[HttpHeaders.Date], sent + (received - sent) / 2)
        }
        return response.ensureSuccess()
    }

    /** Current access token, for the live socket. */
    suspend fun accessToken(): String? = tokens.accessToken()

    /**
     * Forces a token refresh (e.g. the socket rejected the token). Returns true on success, false
     * if the session is no longer valid; throws [AbsException] if the server couldn't be asked.
     */
    suspend fun refreshAccessToken(): Boolean =
        (tokens.accessToken()?.let { refresh(it) } ?: false).also { ok -> if (!ok) onSessionState?.invoke(false) }

    private fun sessionExpired(): Nothing {
        onSessionState?.invoke(false)
        throw AbsException.Unauthorized()
    }

    /**
     * Returns true if a new access token is available, false if the server rejected the refresh
     * token (the user must sign in again). Other failures throw: [AbsException.Network] when the
     * server can't be reached, [AbsException.Http] for any other error status, so a server or
     * proxy outage isn't reported as an expired session.
     */
    private suspend fun refresh(failedToken: String): Boolean = refreshMutex.withLock {
        val current = tokens.accessToken()
        if (current != null && current != failedToken) return true // another caller refreshed already
        val refreshToken = tokens.refreshToken() ?: return false
        // ABS replaces the refresh token as soon as it gets this request, and accepts the old one
        // for only a short grace period. If the caller is cancelled in between (Android stopping
        // background work, say), the new token would be lost and the session with it, so finish
        // and save the refresh even then. The HTTP client's timeouts bound how long this can take.
        withContext(NonCancellable) {
            val response = network {
                http.post("$baseUrl/auth/refresh") { header("x-refresh-token", refreshToken) }
            }
            when {
                response.status == HttpStatusCode.Unauthorized -> false
                !response.status.isSuccess() ->
                    throw AbsException.Http(response.status.value, runCatching { response.bodyAsText() }.getOrDefault(""))
                else -> {
                    val user = network { response.body<AbsRefreshResponse>() }.user
                    val access = user.accessToken ?: user.token
                        ?: throw AbsException.Http(response.status.value, "The server didn't return a token.")
                    tokens.updateTokens(access, user.refreshToken ?: refreshToken)
                    true
                }
            }
        }
    }

    companion object {
        /** A bookmark's time as the server reads it back from the path (`Number(req.params.time)`). */
        internal fun bookmarkTimePath(time: Double): String =
            if (time == Math.floor(time) && kotlin.math.abs(time) < 1e15) time.toLong().toString() else time.toString()

        /** Free space to leave on top of the book's size. */
        private const val SPACE_MARGIN = 20L * 1024 * 1024

        /** Adds a scheme if missing and strips trailing slashes. */
        fun normalizeServerUrl(input: String): String {
            val trimmed = input.trim().trimEnd('/')
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
        }

        suspend fun status(http: HttpClient, baseUrl: String): AbsStatus {
            val response = network { http.get("$baseUrl/status") }
            if (!response.status.isSuccess()) {
                throw AbsException.InvalidServer("That doesn't look like an Audiobookshelf server (HTTP ${response.status.value}).")
            }
            return try {
                response.body()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                throw AbsException.InvalidServer("That doesn't look like an Audiobookshelf server.")
            }
        }

        suspend fun login(http: HttpClient, baseUrl: String, username: String, password: String): AbsLoginResponse {
            val response = network {
                http.post("$baseUrl/login") {
                    header("x-return-tokens", "true")
                    contentType(ContentType.Application.Json)
                    setBody(AbsLoginRequest(username, password))
                }
            }
            if (response.status == HttpStatusCode.Unauthorized) {
                throw AbsException.InvalidServer("Wrong username or password.")
            }
            return response.ensureSuccess().body()
        }

        private suspend fun HttpResponse.ensureSuccess(): HttpResponse = when {
            status.isSuccess() -> this
            status == HttpStatusCode.Unauthorized -> throw AbsException.Unauthorized()
            status == HttpStatusCode.NotFound -> throw AbsException.NotFound("Item")
            else -> throw AbsException.Http(status.value, runCatching { bodyAsText() }.getOrDefault(""))
        }

        private inline fun <T> network(block: () -> T): T = try {
            block()
        } catch (e: AbsException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw AbsException.Network(e)
        }

        private fun HttpRequestBuilder.bearer(token: String) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
    }
}

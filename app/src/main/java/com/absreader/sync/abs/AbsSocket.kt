package com.absreader.sync.abs

import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.json.JSONObject

/**
 * Audiobookshelf's socket.io channel. After connecting, the client sends `auth` with its token;
 * the server answers `init` or `auth_failed`. Progress saved through the REST API (the ABS web
 * reader, this app) arrives as `user_updated` carrying the user's whole `mediaProgress` list;
 * playback sessions send `user_item_progress_updated` with a single record.
 */
class AbsSocket(
    baseUrl: String,
    okHttp: OkHttpClient,
    private val json: Json,
    private val token: () -> String?,
    private val listener: Listener,
) {
    interface Listener {
        fun onAuthenticated()
        fun onAuthFailed()
        /** One or more progress records; `user_updated` delivers the user's whole list at once. */
        fun onProgress(progress: List<AbsMediaProgress>)
        /** `user_updated`: the user's complete progress list, possibly empty. */
        fun onUserUpdated(all: List<AbsMediaProgress>) {
            if (all.isNotEmpty()) onProgress(all)
        }
        /** `user_updated`: the user's bookmarks, all items, when the payload carries them. */
        fun onBookmarks(all: List<AbsBookmark>) = Unit
        fun onDisconnected()
        fun onError(message: String) = Unit
    }

    private val socket: Socket = IO.socket(
        // A server under a sub-path (https://host/abs) serves socket.io at /abs/socket.io; the URL
        // passed to IO.socket must be the origin, or its path is taken as a namespace.
        origin(baseUrl),
        IO.Options.builder()
            .setPath(basePath(baseUrl) + "/socket.io")
            .setTransports(arrayOf("websocket", "polling"))
            .setReconnection(true)
            .setReconnectionDelay(2_000)
            .setReconnectionDelayMax(60_000)
            .build()
            .also {
                it.callFactory = okHttp
                it.webSocketFactory = okHttp
            },
    )

    init {
        socket.on(Socket.EVENT_CONNECT) { token()?.let { socket.emit("auth", it) } }
        socket.on("init") { listener.onAuthenticated() }
        socket.on("auth_failed") { listener.onAuthFailed() }
        socket.on(Socket.EVENT_DISCONNECT) { listener.onDisconnected() }
        socket.on(Socket.EVENT_CONNECT_ERROR) { args ->
            val e = args.firstOrNull()
            listener.onError((e as? Throwable)?.let { t -> generateSequence(t) { it.cause }.joinToString(" <- ") { it.toString() } } ?: e.toString())
        }
        socket.on("user_item_progress_updated") { args -> parseProgress(args.firstOrNull())?.let { listener.onProgress(listOf(it)) } }
        socket.on("user_updated") { args ->
            val payload = args.firstOrNull()
            parseUserProgressOrNull(json, payload)?.let(listener::onUserUpdated)
            parseUserBookmarksOrNull(json, payload)?.let(listener::onBookmarks)
        }
    }

    fun connect() {
        socket.connect()
    }

    /** Re-sends auth (e.g. after a token refresh) without dropping the connection. */
    fun reauthenticate() {
        if (socket.connected()) token()?.let { socket.emit("auth", it) } else socket.connect()
    }

    fun close() {
        socket.off()
        socket.disconnect()
        socket.close()
    }

    /** The event payload is `{ id, sessionId, deviceDescription, data: <media progress> }`. */
    internal fun parseProgress(payload: Any?): AbsMediaProgress? = parseProgressPayload(json, payload)

    companion object {
        /** `user_updated` payload: the user object, whose `mediaProgress` lists every item's progress. */
        fun parseUserProgress(json: Json, payload: Any?): List<AbsMediaProgress> =
            parseUserProgressOrNull(json, payload).orEmpty()

        /** Null when the payload has no `mediaProgress` list, so an empty list really means none. */
        fun parseUserProgressOrNull(json: Json, payload: Any?): List<AbsMediaProgress>? {
            val list = (payload as? JSONObject)?.optJSONArray("mediaProgress") ?: return null
            return (0 until list.length()).mapNotNull { i ->
                list.optJSONObject(i)?.let { runCatching { json.decodeFromString<AbsMediaProgress>(it.toString()) }.getOrNull() }
            }
        }

        /** The `bookmarks` of a `user_updated` payload; null when it has none, so that isn't taken as "no bookmarks". */
        fun parseUserBookmarksOrNull(json: Json, payload: Any?): List<AbsBookmark>? {
            val list = (payload as? JSONObject)?.optJSONArray("bookmarks") ?: return null
            return (0 until list.length()).mapNotNull { i ->
                list.optJSONObject(i)?.let { runCatching { json.decodeFromString<AbsBookmark>(it.toString()) }.getOrNull() }
            }
        }

        internal fun origin(baseUrl: String): String {
            val uri = java.net.URI(baseUrl)
            return java.net.URI(uri.scheme, null, uri.host, uri.port, null, null, null).toString()
        }

        internal fun basePath(baseUrl: String): String = java.net.URI(baseUrl).path.orEmpty().trimEnd('/')

        fun parseProgressPayload(json: Json, payload: Any?): AbsMediaProgress? {
            val obj = payload as? JSONObject ?: return null
            val data = obj.optJSONObject("data") ?: return null
            return runCatching { json.decodeFromString<AbsMediaProgress>(data.toString()) }.getOrNull()
        }
    }
}

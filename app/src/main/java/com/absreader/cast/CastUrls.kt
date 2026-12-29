package com.absreader.cast

import com.absreader.sync.abs.AbsAudioTrack
import com.absreader.update.Version
import java.net.URLEncoder

/**
 * The addresses a Cast receiver plays from. A receiver fetches the files itself and can't send
 * the account's bearer token, so each address carries its own access, the way the official
 * Audiobookshelf app casts:
 * - transcoded (HLS) streams, under `/hls/`, need no token;
 * - since server 2.22.0, `/public/session/:id/track/:index` serves the files of an open playback
 *   session without a token (the session id is the key, and it stops working when the session
 *   closes), so a short-lived access token can't expire mid-book;
 * - otherwise the file route, `/api/items/:id/file/:ino`, takes the token as a `token` query
 *   parameter (the server reads the JWT from the Authorization header or `?token=`).
 *
 * Kept free of Android for tests.
 */
object CastUrls {
    private val PUBLIC_SESSION_TRACKS = Version(listOf(2, 22, 0))
    private val PUBLIC_COVERS = Version(listOf(2, 17, 0))

    /**
     * Where the receiver plays [track] of the server session [sessionId] from. [sessionOpen] is false
     * once the server has dropped the session; [serverVersion] is null when unknown, which takes the
     * token route that every server version accepts.
     */
    fun track(
        baseUrl: String,
        track: AbsAudioTrack,
        sessionId: String?,
        sessionOpen: Boolean,
        serverVersion: String?,
        token: String?,
    ): String {
        val base = baseUrl.trimEnd('/')
        if (isHls(track.contentUrl)) return base + track.contentUrl
        if (sessionId != null && sessionOpen && atLeast(serverVersion, PUBLIC_SESSION_TRACKS)) {
            return "$base/public/session/${encode(sessionId)}/track/${track.index}"
        }
        return withToken(base + track.contentUrl, token)
    }

    /**
     * The cover for the receiver's screen, public since server 2.17.0; null on older servers, which
     * would need the token. The cover's address is also the media session's artwork, which other
     * apps on the phone can read (media controls, notification listeners), so it never carries the
     * token. A server of unknown version gets the public address: an older one just shows no cover.
     */
    fun cover(coverUrl: String, serverVersion: String?): String? {
        val version = serverVersion?.let(Version::parse) ?: return coverUrl
        return coverUrl.takeIf { version >= PUBLIC_COVERS }
    }

    /** [url] with `token=` added to its query; unchanged without a token. */
    fun withToken(url: String, token: String?): String {
        if (token.isNullOrBlank()) return url
        val separator = if ('?' in url) '&' else '?'
        return "$url${separator}token=${encode(token)}"
    }

    fun isHls(contentUrl: String): Boolean = contentUrl.contains("/hls/")

    /** The content type the receiver is told: the server's, else one guessed from the file name. */
    fun mimeType(track: AbsAudioTrack): String {
        track.mimeType?.takeIf { it.isNotBlank() }?.let { return it }
        if (isHls(track.contentUrl)) return HLS_MIME_TYPE
        val ext = (track.metadata?.ext ?: track.metadata?.filename?.substringAfterLast('.', ""))
            ?.trim()?.removePrefix(".")?.lowercase()
        return when (ext) {
            "m4a", "m4b", "mp4", "aac" -> "audio/mp4"
            "flac" -> "audio/flac"
            "ogg", "oga", "opus" -> "audio/ogg"
            "webm" -> "audio/webm"
            "wav" -> "audio/wav"
            else -> "audio/mpeg"
        }
    }

    private fun atLeast(serverVersion: String?, minimum: Version): Boolean {
        val version = serverVersion?.let(Version::parse) ?: return false
        return version >= minimum
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    const val HLS_MIME_TYPE = "application/x-mpegURL"
}

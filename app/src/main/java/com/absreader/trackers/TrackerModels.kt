package com.absreader.trackers

enum class TrackerId(val displayName: String) { Hardcover("Hardcover") }

/** A book on a tracker, as shown when matching. */
data class TrackerBook(
    val remoteId: String,
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val pages: Int? = null,
    /** Tracker-specific edition (Hardcover edition id) when matched by ISBN. */
    val editionId: String? = null,
    val year: Int? = null,
)

enum class ReadingStatus { WantToRead, Reading, Read }

/**
 * An audiobook edition on a tracker and its length. Listening progress is reported against it in
 * seconds, so the tracker shows the right time listened and the right edition.
 */
data class AudioEdition(val editionId: String, val seconds: Int)

/**
 * What a push left behind on the tracker, stored on the link for the next push. Passed back in,
 * [status] is the status the last push sent (null if the book was never pushed).
 */
data class PushResult(val userBookId: String? = null, val readId: String? = null, val status: ReadingStatus? = null)

/** A book in the user's library. */
data class BookKey(val accountId: String, val itemId: String)

sealed class TrackerException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The user needs to connect (or reconnect) the tracker. */
    class NotConnected(tracker: TrackerId) : TrackerException("Connect ${tracker.displayName} in Settings.")
    class RateLimited(tracker: TrackerId) : TrackerException("${tracker.displayName} is rate limiting requests. Will retry later.")
    class Network(tracker: TrackerId, cause: Throwable) : TrackerException("Can't reach ${tracker.displayName}.", cause)
    class Failed(message: String) : TrackerException(message)

    /**
     * The connection doesn't allow this request: OAuth sign-ins from older versions asked for fewer
     * permissions, and personal tokens can be limited. [scopes] is what the tracker said is missing.
     */
    class MissingScope(tracker: TrackerId, val scopes: String, apiToken: Boolean) : TrackerException(
        if (apiToken) "Your ${tracker.displayName} token doesn't allow this ($scopes). Create a new token and reconnect in Settings."
        else "Reconnect ${tracker.displayName} in Settings to allow this ($scopes).",
    )
}

interface Tracker {
    val id: TrackerId

    /** False when this build can't use the tracker (e.g. no OAuth client id). */
    val available: Boolean get() = true

    suspend fun isConnected(): Boolean

    /** Display name of the connected account. */
    suspend fun accountName(): String?

    suspend fun search(query: String): List<TrackerBook>

    suspend fun findByIsbn(isbn: String): TrackerBook?

    /**
     * Sets the book's status and progress (0..1) on the tracker. [previous] carries ids from the
     * last push so the tracker can skip lookups.
     */
    suspend fun push(book: TrackerBook, status: ReadingStatus, progress: Double, previous: PushResult): PushResult

    /**
     * Like [push], for an audiobook: with [audio], progress (0..1) is sent as time listened on that
     * edition. Trackers without listening progress push it like reading progress.
     */
    suspend fun push(book: TrackerBook, status: ReadingStatus, progress: Double, previous: PushResult, audio: AudioEdition?): PushResult =
        push(book, status, progress, previous)

    /**
     * The tracker's audiobook edition of [book] with its length, preferring the one with [asin].
     * Null when the tracker has none, or doesn't track listening.
     */
    suspend fun findAudioEdition(book: TrackerBook, asin: String?): AudioEdition? = null

    suspend fun disconnect()
}

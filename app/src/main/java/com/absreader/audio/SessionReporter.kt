package com.absreader.audio

import com.absreader.sync.abs.AbsClient
import com.absreader.sync.abs.AbsException
import com.absreader.sync.abs.AbsSessionSync
import kotlin.math.roundToLong

/**
 * Reports the position and time listened to one playback session on the server, which adds up the
 * times it's sent. A report that fails without an answer (a timeout, a lost connection) may have
 * been counted all the same, so the next one first asks the server for its total and leaves out
 * what's in it already. Not safe for concurrent use.
 */
internal class SessionReporter(private val client: AbsClient, private val sessionId: String) {
    /** Time listened the server is known to have counted, in seconds. */
    private var counted = 0.0
    private var unsure = false

    /** Reports [listenedMs] listened and not reported yet. Returns once the server has all of it; throws [AbsException] otherwise. */
    suspend fun sync(position: Double, listenedMs: Long, duration: Double) =
        report(position, listenedMs, duration) { client.syncSession(sessionId, it) }

    /** As [sync], closing the session. */
    suspend fun close(position: Double, listenedMs: Long, duration: Double) =
        report(position, listenedMs, duration) { client.closeSession(sessionId, it) }

    private suspend fun report(position: Double, listenedMs: Long, duration: Double, send: suspend (AbsSessionSync) -> Unit) {
        val base = counted
        if (unsure) {
            counted = maxOf(counted, client.openSession(sessionId).timeListening)
            unsure = false
        }
        // Counted from a report that seemed to fail: still in listenedMs, as it was never confirmed.
        val already = ((counted - base) * 1000).roundToLong() + carriedMs
        carriedMs = already
        val seconds = (listenedMs - already).coerceAtLeast(0) / 1000.0
        try {
            send(AbsSessionSync(position, seconds, duration))
        } catch (e: AbsException.NotFound) {
            throw e
        } catch (e: Throwable) {
            unsure = true
            throw e
        }
        counted += seconds
        carriedMs = 0
    }

    /** Part of the caller's unreported time that the server turned out to have, kept until a report goes through. */
    private var carriedMs = 0L
}

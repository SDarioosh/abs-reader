package com.absreader.stats

import com.absreader.data.db.ReadingSessionEntity

/**
 * Turns reader events into reading sessions. Time between two events counts as reading, up to
 * [maxGapMs]; a longer silence (the reader put the phone down) ends the session. Not thread-safe:
 * call from the main thread.
 */
class ReadingSessionTracker(
    private val accountId: String,
    private val itemId: String,
    private val maxGapMs: Long = 3 * 60_000,
    private val minSessionMs: Long = 15_000,
) {
    private var startedAt = 0L
    private var lastEventAt = 0L
    private var activeMs = 0L
    private var pages = 0
    private var startProgress = 0.0
    private var lastProgress = 0.0
    private var running = false

    /** The reader became visible. */
    fun start(now: Long, progress: Double) {
        if (running) return
        running = true
        startedAt = now
        lastEventAt = now
        activeMs = 0
        pages = 0
        startProgress = progress
        lastProgress = progress
    }

    /** A page turn or other sign the user is reading. Returns a finished session if a long gap split it. */
    fun onPageTurn(now: Long, progress: Double): ReadingSessionEntity? {
        if (!running) {
            start(now, progress)
            return null
        }
        val gap = now - lastEventAt
        if (gap > maxGapMs) {
            val finished = finish(lastEventAt + maxGapMs)
            start(now, lastProgress)
            pages = 1
            lastProgress = progress
            return finished
        }
        activeMs += gap.coerceAtLeast(0)
        lastEventAt = now
        pages++
        lastProgress = progress
        return null
    }

    /** The reader went to the background. Returns the session if it was long enough to keep. */
    fun stop(now: Long): ReadingSessionEntity? {
        if (!running) return null
        return finish(now)
    }

    private fun finish(now: Long): ReadingSessionEntity? {
        running = false
        val total = activeMs + (now - lastEventAt).coerceIn(0, maxGapMs)
        if (total < minSessionMs) return null
        return ReadingSessionEntity(
            accountId = accountId,
            itemId = itemId,
            startedAt = startedAt,
            endedAt = now,
            durationMs = total,
            pagesTurned = pages,
            startProgress = startProgress,
            endProgress = lastProgress,
        )
    }
}

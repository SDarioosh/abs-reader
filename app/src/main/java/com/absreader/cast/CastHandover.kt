package com.absreader.cast

import com.absreader.audio.AudioTimeline

/**
 * Moving a book between the phone's player and a Cast receiver. Both players play the book as a
 * list of files, and the lists can differ (a download on the phone, the server's files on the
 * receiver), so a position is carried over as seconds into the whole book and placed on the
 * other list from there. Kept free of Android for tests.
 */
object CastHandover {
    /** The speeds Media3's Cast player accepts; the receiver plays faster or slower requests at the limit. */
    const val MIN_SPEED = 0.5f
    const val MAX_SPEED = 2f

    /** Within this many seconds of the end, a receiver that stopped has finished the book. */
    const val END_SLACK_SECONDS = 5.0

    /** A position in the book, and where that is in a player's list of files. */
    data class Target(val position: Double, val index: Int, val offsetMs: Long)

    /**
     * Where the other player starts: the position [index]/[offsetMs] of the player handing over
     * (whose files are [from]) mapped onto the files of the player taking over ([to]).
     */
    fun move(from: AudioTimeline, index: Int, offsetMs: Long, to: AudioTimeline): Target =
        at(from.positionOf(index, offsetMs), to)

    /** Where [position] seconds into the book is on [timeline]'s files. */
    fun at(position: Double, timeline: AudioTimeline): Target {
        val (index, offsetMs) = timeline.locate(position)
        return Target(timeline.positionOf(index, offsetMs), index, offsetMs)
    }

    /** The speed to ask a receiver for. */
    fun speed(speed: Float): Float = speed.coerceIn(MIN_SPEED, MAX_SPEED)

    /** True when [speed] is outside what a receiver plays, so the player can say so. */
    fun limited(speed: Float): Boolean = speed > MAX_SPEED + 0.001f || speed < MIN_SPEED - 0.001f

    /** A receiver that went idle at [position] has played the book to its end. */
    fun finished(position: Double, duration: Double): Boolean = duration > 0 && position >= duration - END_SLACK_SECONDS
}

package com.absreader.audio

import java.time.ZonedDateTime
import kotlin.math.sqrt

/**
 * How far back playback goes when it resumes after a pause, so the listener catches the thread
 * again. Scaled by how long it was paused, as the Audiobookshelf app does. Pure, for tests.
 */
object AutoRewind {
    /** Seconds to go back after a pause of [pausedMs]; nothing after a pause of under 10 seconds. */
    fun seconds(pausedMs: Long): Double = when {
        pausedMs < 10_000L -> 0.0
        pausedMs < 60_000L -> 3.0
        pausedMs < 5 * 60_000L -> 10.0
        pausedMs < 30 * 60_000L -> 20.0
        else -> 30.0
    }
}

/** The jump back and forward times offered in Settings, in seconds. */
val JUMP_CHOICES = listOf(5, 10, 15, 30, 60)

/** Sleep timer lengths offered for the automatic sleep timer, in minutes. */
val AUTO_SLEEP_LENGTHS = listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)

/**
 * A daily stretch of the clock, in minutes after midnight (0 until 1440). A window whose end is
 * before its start runs past midnight (22:00 to 06:00). Start is inside, end is not; a window
 * that starts and ends at the same minute is empty.
 */
data class SleepWindow(val startMinute: Int, val endMinute: Int) {
    fun contains(minuteOfDay: Int): Boolean {
        val m = Math.floorMod(minuteOfDay, MINUTES_PER_DAY)
        val start = Math.floorMod(startMinute, MINUTES_PER_DAY)
        val end = Math.floorMod(endMinute, MINUTES_PER_DAY)
        return when {
            start == end -> false
            start < end -> m in start until end
            else -> m >= start || m < end
        }
    }

    /** When the window that [now] is in began (yesterday evening for a window past midnight); null outside it. */
    fun occurrenceStart(now: ZonedDateTime): ZonedDateTime? {
        val minute = now.hour * 60 + now.minute
        if (!contains(minute)) return null
        val start = Math.floorMod(startMinute, MINUTES_PER_DAY)
        val today = now.toLocalDate().atStartOfDay(now.zone).plusMinutes(start.toLong())
        return if (minute >= start) today else today.minusDays(1)
    }

    companion object {
        const val MINUTES_PER_DAY = 24 * 60
    }
}

/** Whether the automatic sleep timer starts when playback starts. Pure, for tests. */
object AutoSleep {
    /**
     * True when playback starting at [now] should start the automatic sleep timer: it's on, [now] is
     * in the [window], no timer is running, and the user hasn't turned an automatic timer off since
     * this night's window began ([dismissedAtMs], epoch ms).
     */
    fun shouldStart(enabled: Boolean, window: SleepWindow, now: ZonedDateTime, timerActive: Boolean, dismissedAtMs: Long?): Boolean {
        if (!enabled || timerActive) return false
        val start = window.occurrenceStart(now) ?: return false
        return dismissedAtMs == null || dismissedAtMs < start.toInstant().toEpochMilli()
    }
}

/** The volume in the last seconds before the sleep timer pauses: a short, even fade. Pure, for tests. */
object SleepFade {
    const val FADE_SECONDS = 10.0
    const val MIN_VOLUME = 0.1f

    /** Full volume until [FADE_SECONDS] remain, then down to [MIN_VOLUME] at the end. */
    fun volume(remainingSeconds: Double): Float {
        if (remainingSeconds.isNaN() || remainingSeconds >= FADE_SECONDS) return 1f
        val fraction = (remainingSeconds.coerceAtLeast(0.0) / FADE_SECONDS).toFloat()
        return MIN_VOLUME + (1f - MIN_VOLUME) * fraction
    }
}

/**
 * Tells a deliberate shake from the phone being picked up or put down: two jolts above
 * [thresholdG] (in units of gravity) within [windowMs], at least [minGapMs] apart so one jolt
 * isn't counted twice. After a shake nothing counts for [cooldownMs]. Pure, for tests: feed it
 * accelerometer readings (m/s², gravity included) with their times.
 */
class ShakeDetector(
    private val thresholdG: Float = 2.2f,
    private val minGapMs: Long = 150,
    private val windowMs: Long = 1_200,
    private val cooldownMs: Long = 2_000,
) {
    private var firstJoltAt = Long.MIN_VALUE
    private var lastJoltAt = Long.MIN_VALUE
    private var jolts = 0
    private var shakeAt = Long.MIN_VALUE

    /** Returns true when this reading completes a shake. */
    fun onReading(x: Float, y: Float, z: Float, nowMs: Long): Boolean {
        if (shakeAt != Long.MIN_VALUE && nowMs - shakeAt < cooldownMs) return false
        if (gForce(x, y, z) <= thresholdG) return false
        if (jolts > 0 && nowMs - lastJoltAt < minGapMs) return false
        if (jolts == 0 || nowMs - firstJoltAt > windowMs) {
            jolts = 1
            firstJoltAt = nowMs
            lastJoltAt = nowMs
            return false
        }
        jolts++
        lastJoltAt = nowMs
        if (jolts >= JOLTS_PER_SHAKE) {
            jolts = 0
            shakeAt = nowMs
            return true
        }
        return false
    }

    fun reset() {
        jolts = 0
        shakeAt = Long.MIN_VALUE
    }

    companion object {
        const val GRAVITY = 9.80665f
        const val JOLTS_PER_SHAKE = 2

        /** The acceleration in units of gravity; about 1 while the phone is still. */
        fun gForce(x: Float, y: Float, z: Float): Float {
            val gx = x / GRAVITY
            val gy = y / GRAVITY
            val gz = z / GRAVITY
            return sqrt(gx * gx + gy * gy + gz * gz)
        }
    }
}

/**
 * What the paused player does with a position that another device saved for its book (see
 * [ListeningRepository.remoteChanges]). Pure, for tests.
 */
object RemotePickup {
    enum class Action {
        /** Leave the player where it is. */
        None,
        /** Move the player there. */
        Seek,
        /**
         * Leave the player, but don't save its position over the other device's when the book is
         * closed here without being played or moved: the book was finished elsewhere.
         */
        KeepRemote,
    }

    /**
     * [msSinceLocalChange] is how long ago this device last moved or saved the position, and
     * [moveSeconds] how far the other device's position is from the player's.
     */
    fun decide(finished: Boolean, msSinceLocalChange: Long, moveSeconds: Double): Action = when {
        finished -> Action.KeepRemote
        // This device's own syncs come back from the server too; a change made here just now wins.
        msSinceLocalChange < QUIET_MS -> Action.None
        moveSeconds < MIN_MOVE_SECONDS -> Action.None
        else -> Action.Seek
    }

    /** A position from another device is ignored this long after this device moved or saved its own (ms). */
    const val QUIET_MS = 5_000L
    /** A position from another device this close to the one here isn't worth a seek (seconds). */
    const val MIN_MOVE_SECONDS = 2.0
}

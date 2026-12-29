package com.absreader.audio

/** One audio file of a book: where it starts in the book and how long it is, in seconds. */
data class TrackSpan(val startOffset: Double, val duration: Double)

/** A chapter, in seconds over the whole book. */
data class ChapterSpan(val start: Double, val end: Double, val title: String)

/**
 * Maps between a position in the whole book (what Audiobookshelf stores and the user sees) and a
 * position in one of its files (what the player plays). Kept free of Android for tests.
 */
class AudioTimeline(tracks: List<TrackSpan>, chapters: List<ChapterSpan>, duration: Double = 0.0) {
    val tracks: List<TrackSpan> = tracks.sortedBy { it.startOffset }
    val chapters: List<ChapterSpan> = chapters.filter { it.end > it.start }.sortedBy { it.start }

    /** The server's length when it gave one, otherwise the end of the last file. */
    val duration: Double = duration.takeIf { it > 0 }
        ?: this.tracks.lastOrNull()?.let { it.startOffset + it.duration } ?: 0.0

    /** The file index and the offset into it, in ms, for [seconds] into the book. */
    fun locate(seconds: Double): Pair<Int, Long> {
        if (tracks.isEmpty()) return 0 to 0L
        val t = seconds.coerceIn(0.0, duration)
        val index = tracks.indexOfLast { it.startOffset <= t + EPSILON }.coerceAtLeast(0)
        val track = tracks[index]
        val offsetMs = ((t - track.startOffset) * 1000).toLong().coerceIn(0L, (track.duration * 1000).toLong().coerceAtLeast(0L))
        return index to offsetMs
    }

    /** The position in the book of [offsetMs] into file [index]. */
    fun positionOf(index: Int, offsetMs: Long): Double {
        val start = tracks.getOrNull(index)?.startOffset ?: 0.0
        return (start + offsetMs.coerceAtLeast(0L) / 1000.0).coerceIn(0.0, duration)
    }

    /** The chapter playing at [seconds], or -1 when the book has no chapters. */
    fun chapterIndexAt(seconds: Double): Int =
        if (chapters.isEmpty()) -1 else chapters.indexOfLast { it.start <= seconds + EPSILON }.coerceAtLeast(0)

    fun chapterAt(seconds: Double): ChapterSpan? = chapters.getOrNull(chapterIndexAt(seconds))

    /**
     * Where "previous chapter" goes: the start of this chapter, or of the one before when the
     * current one started less than [restartWindow] seconds ago (like a music player's back button).
     */
    fun previousChapterStart(seconds: Double, restartWindow: Double = 3.0): Double {
        val index = chapterIndexAt(seconds)
        if (index < 0) return 0.0
        val chapter = chapters[index]
        return if (seconds - chapter.start > restartWindow || index == 0) chapter.start else chapters[index - 1].start
    }

    /** The start of the next chapter, or null in the last one (or a book without chapters). */
    fun nextChapterStart(seconds: Double): Double? {
        val index = chapterIndexAt(seconds)
        if (index < 0) return null
        return chapters.getOrNull(index + 1)?.start
    }

    /** Where the chapter at [seconds] ends; the end of the book when there are no chapters. */
    fun chapterEnd(seconds: Double): Double = chapterAt(seconds)?.end?.coerceAtMost(duration) ?: duration

    private companion object {
        /** Tolerance for floating point offsets from the server (a millisecond). */
        const val EPSILON = 0.001
    }
}

/** The sleep timer: off, at a time, or at the end of the chapter that was playing when it was set. */
sealed interface AudioSleepTimer {
    data object Off : AudioSleepTimer
    /**
     * [lengthMs] is how long it was set for, so a shake can start it again; [auto] when the
     * automatic sleep timer set it.
     */
    data class At(val endsAtMs: Long, val lengthMs: Long = 0, val auto: Boolean = false) : AudioSleepTimer
    /** [endsAt] is the chapter's end in book seconds. */
    data class EndOfChapter(val endsAt: Double) : AudioSleepTimer

    /** The timer after [ms] in which nothing played: a minutes timer only counts listening. */
    fun heldFor(ms: Long): AudioSleepTimer = if (this is At && ms > 0) copy(endsAtMs = endsAtMs + ms) else this

    /** The timer after moving to [seconds]: past its chapter, it's for the end of the chapter there. */
    fun afterSeek(seconds: Double, timeline: AudioTimeline): AudioSleepTimer {
        if (this !is EndOfChapter || !due(0, seconds)) return this
        // Half a second on, in case the seek landed just short of the next chapter.
        val end = timeline.chapterEnd(seconds + 0.5)
        return if (end > endsAt) EndOfChapter(end) else this
    }

    /** Whether playback should stop now. */
    fun due(nowMs: Long, positionSeconds: Double): Boolean = when (this) {
        Off -> false
        is At -> nowMs >= endsAtMs
        // A quarter second early: the next tick would already be in the next chapter.
        is EndOfChapter -> positionSeconds >= endsAt - 0.25
    }

    /** Seconds of listening left before it pauses, at [speed]; null when it's off. */
    fun remainingSeconds(nowMs: Long, positionSeconds: Double, speed: Float): Double? = when (this) {
        Off -> null
        is At -> ((endsAtMs - nowMs) / 1000.0).coerceAtLeast(0.0)
        is EndOfChapter -> ((endsAt - positionSeconds) / speed.coerceAtLeast(0.1f)).coerceAtLeast(0.0)
    }
}

/** Formats book seconds as H:MM:SS, or M:SS under an hour. */
fun formatClock(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toLong()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** Formats a length as "5 h 12 min" or "12 min", for "left in the book". */
fun formatLength(seconds: Double): String {
    val minutes = (seconds.coerceAtLeast(0.0) / 60).toLong()
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h > 0 && m > 0 -> "$h h $m min"
        h > 0 -> "$h h"
        else -> "$m min"
    }
}

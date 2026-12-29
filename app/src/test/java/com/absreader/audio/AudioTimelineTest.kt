package com.absreader.audio

import com.absreader.data.db.ListeningEntity
import com.absreader.sync.abs.AbsMediaProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTimelineTest {
    // Three files of 100, 200 and 50 seconds, given out of order as a server might.
    private val timeline = AudioTimeline(
        tracks = listOf(TrackSpan(300.0, 50.0), TrackSpan(0.0, 100.0), TrackSpan(100.0, 200.0)),
        chapters = listOf(
            ChapterSpan(0.0, 120.0, "One"),
            ChapterSpan(120.0, 250.0, "Two"),
            ChapterSpan(250.0, 350.0, "Three"),
            ChapterSpan(350.0, 350.0, "Empty"),
        ),
    )

    @Test fun `the length comes from the files when the server gives none`() {
        assertEquals(350.0, timeline.duration, 0.0)
        assertEquals(500.0, AudioTimeline(listOf(TrackSpan(0.0, 100.0)), emptyList(), 500.0).duration, 0.0)
    }

    @Test fun `a book position maps to a file and back`() {
        assertEquals(0 to 0L, timeline.locate(0.0))
        assertEquals(0 to 99_500L, timeline.locate(99.5))
        assertEquals(1 to 0L, timeline.locate(100.0))
        assertEquals(1 to 150_250L, timeline.locate(250.25))
        assertEquals(2 to 10_000L, timeline.locate(310.0))
        assertEquals(250.25, timeline.positionOf(1, 150_250L), 1e-9)
        assertEquals(310.0, timeline.positionOf(2, 10_000L), 1e-9)
    }

    @Test fun `positions outside the book are clamped`() {
        assertEquals(0 to 0L, timeline.locate(-5.0))
        assertEquals(2 to 50_000L, timeline.locate(1_000.0))
        assertEquals(350.0, timeline.positionOf(2, 999_000L), 0.0)
    }

    @Test fun `empty chapters are dropped and the current one is found`() {
        assertEquals(3, timeline.chapters.size)
        assertEquals(0, timeline.chapterIndexAt(10.0))
        assertEquals(1, timeline.chapterIndexAt(120.0))
        assertEquals("Three", timeline.chapterAt(349.0)?.title)
        assertEquals(-1, AudioTimeline(listOf(TrackSpan(0.0, 10.0)), emptyList()).chapterIndexAt(5.0))
    }

    @Test fun `previous restarts the chapter unless it just began`() {
        assertEquals(120.0, timeline.previousChapterStart(200.0), 0.0)
        assertEquals(0.0, timeline.previousChapterStart(121.0), 0.0)
        assertEquals(0.0, timeline.previousChapterStart(1.0), 0.0)
    }

    @Test fun `next goes to the following chapter, and nowhere from the last`() {
        assertEquals(120.0, timeline.nextChapterStart(5.0)!!, 0.0)
        assertNull(timeline.nextChapterStart(300.0))
        assertEquals(250.0, timeline.chapterEnd(200.0), 0.0)
        assertEquals(350.0, AudioTimeline(listOf(TrackSpan(0.0, 350.0)), emptyList()).chapterEnd(10.0), 0.0)
    }

    @Test fun `the sleep timer is due at its time or at the chapter's end`() {
        assertFalse(AudioSleepTimer.Off.due(Long.MAX_VALUE, 1e9))
        assertFalse(AudioSleepTimer.At(10_000).due(9_999, 0.0))
        assertTrue(AudioSleepTimer.At(10_000).due(10_000, 0.0))
        assertFalse(AudioSleepTimer.EndOfChapter(250.0).due(0, 249.0))
        assertTrue(AudioSleepTimer.EndOfChapter(250.0).due(0, 249.8))
    }

    @Test fun `clock and length formats`() {
        assertEquals("0:05", formatClock(5.4))
        assertEquals("12:03", formatClock(723.0))
        assertEquals("1:02:03", formatClock(3_723.0))
        assertEquals("12 min", formatLength(723.0))
        assertEquals("5 h", formatLength(18_000.0))
        assertEquals("5 h 12 min", formatLength(18_720.0))
    }

    private fun local(dirty: Boolean, localAt: Long, remoteAt: Long) =
        ListeningEntity("a", "i", 100.0, 1_000.0, false, localAt, remoteAt, dirty)

    @Test fun `the server's listening position wins only when newer`() {
        val remote = AbsMediaProgress(libraryItemId = "i", currentTime = 500.0, duration = 1_000.0, lastUpdate = 5_000)
        assertTrue(ListeningMerge.takeRemote(null, remote))
        assertTrue(ListeningMerge.takeRemote(local(dirty = false, localAt = 1_000, remoteAt = 1_000), remote))
        assertFalse(ListeningMerge.takeRemote(local(dirty = false, localAt = 1_000, remoteAt = 5_000), remote))
        // Listened here offline after the server's copy was saved: keep ours.
        assertFalse(ListeningMerge.takeRemote(local(dirty = true, localAt = 6_000, remoteAt = 1_000), remote))
        // An ebook-only record carries no listening position.
        assertFalse(ListeningMerge.takeRemote(null, AbsMediaProgress(libraryItemId = "i", ebookProgress = 0.5, lastUpdate = 9_000)))
    }
}

package com.absreader.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class ListeningExtrasTest {
    @Test fun `rewind grows with the length of the pause`() {
        assertEquals(0.0, AutoRewind.seconds(0), 0.0)
        assertEquals(0.0, AutoRewind.seconds(9_999), 0.0)
        assertEquals(3.0, AutoRewind.seconds(10_000), 0.0)
        assertEquals(3.0, AutoRewind.seconds(59_999), 0.0)
        assertEquals(10.0, AutoRewind.seconds(60_000), 0.0)
        assertEquals(20.0, AutoRewind.seconds(5 * 60_000L), 0.0)
        assertEquals(30.0, AutoRewind.seconds(30 * 60_000L), 0.0)
        assertEquals(30.0, AutoRewind.seconds(24 * 3_600_000L), 0.0)
    }

    @Test fun `a sleep window past midnight wraps`() {
        val night = SleepWindow(22 * 60, 6 * 60)
        assertTrue(night.contains(22 * 60))
        assertTrue(night.contains(23 * 60 + 59))
        assertTrue(night.contains(0))
        assertTrue(night.contains(5 * 60 + 59))
        assertFalse(night.contains(6 * 60))
        assertFalse(night.contains(12 * 60))
        assertFalse(night.contains(21 * 60 + 59))
    }

    @Test fun `a sleep window within a day doesn't wrap, and an empty one holds nothing`() {
        val evening = SleepWindow(20 * 60, 23 * 60)
        assertTrue(evening.contains(20 * 60))
        assertTrue(evening.contains(22 * 60 + 59))
        assertFalse(evening.contains(23 * 60))
        assertFalse(evening.contains(60))
        assertFalse(SleepWindow(600, 600).contains(600))
    }

    @Test fun `the window's start is last evening after midnight`() {
        val night = SleepWindow(22 * 60, 6 * 60)
        assertEquals(at(2026, 3, 1, 22, 0), night.occurrenceStart(at(2026, 3, 2, 1, 30)))
        assertEquals(at(2026, 3, 1, 22, 0), night.occurrenceStart(at(2026, 3, 1, 23, 15)))
        assertNull(night.occurrenceStart(at(2026, 3, 1, 12, 0)))
    }

    @Test fun `the automatic sleep timer starts in its window unless dismissed tonight`() {
        val night = SleepWindow(22 * 60, 6 * 60)
        val now = at(2026, 3, 2, 0, 30)
        assertTrue(AutoSleep.shouldStart(true, night, now, timerActive = false, dismissedAtMs = null))
        assertFalse(AutoSleep.shouldStart(false, night, now, timerActive = false, dismissedAtMs = null))
        assertFalse(AutoSleep.shouldStart(true, night, now, timerActive = true, dismissedAtMs = null))
        assertFalse(AutoSleep.shouldStart(true, night, at(2026, 3, 2, 12, 0), timerActive = false, dismissedAtMs = null))
        // Turned off at 23:00 tonight: stays off until the window is over.
        assertFalse(AutoSleep.shouldStart(true, night, now, timerActive = false, dismissedAtMs = millis(at(2026, 3, 1, 23, 0))))
        // Turned off last night: tonight it starts again.
        assertTrue(AutoSleep.shouldStart(true, night, now, timerActive = false, dismissedAtMs = millis(at(2026, 2, 28, 23, 0))))
    }

    @Test fun `the fade starts in the last seconds and doesn't go silent`() {
        assertEquals(1f, SleepFade.volume(60.0), 0f)
        assertEquals(1f, SleepFade.volume(SleepFade.FADE_SECONDS), 0f)
        assertEquals(0.55f, SleepFade.volume(SleepFade.FADE_SECONDS / 2), 0.001f)
        assertEquals(SleepFade.MIN_VOLUME, SleepFade.volume(0.0), 0f)
        assertEquals(SleepFade.MIN_VOLUME, SleepFade.volume(-3.0), 0f)
        assertTrue(SleepFade.volume(2.0) < SleepFade.volume(8.0))
    }

    @Test fun `the sleep timer's time left`() {
        assertNull(AudioSleepTimer.Off.remainingSeconds(0, 0.0, 1f))
        assertEquals(30.0, AudioSleepTimer.At(40_000).remainingSeconds(10_000, 0.0, 1f)!!, 0.0)
        assertEquals(0.0, AudioSleepTimer.At(40_000).remainingSeconds(50_000, 0.0, 1f)!!, 0.0)
        // Twice as fast: a chapter's last 60 seconds take 30.
        assertEquals(30.0, AudioSleepTimer.EndOfChapter(160.0).remainingSeconds(0, 100.0, 2f)!!, 0.0)
    }

    @Test fun `two jolts make a shake, one doesn't`() {
        val d = ShakeDetector()
        val g = ShakeDetector.GRAVITY
        // Lying still.
        assertFalse(d.onReading(0f, 0f, g, 0))
        // Put down hard once.
        assertFalse(d.onReading(0f, 0f, 3 * g, 100))
        assertFalse(d.onReading(0f, 0f, g, 200))
        // A second jolt long after isn't a shake either.
        assertFalse(d.onReading(3 * g, 0f, 0f, 5_000))
        // ...but one soon after it is.
        assertTrue(d.onReading(-3 * g, 0f, 0f, 5_400))
    }

    @Test fun `one jolt isn't counted twice, and a shake is followed by a pause`() {
        val d = ShakeDetector()
        val g = ShakeDetector.GRAVITY
        assertFalse(d.onReading(3 * g, 0f, 0f, 1_000))
        // Readings of the same jolt, too close together to be a second one.
        assertFalse(d.onReading(3 * g, 0f, 0f, 1_050))
        assertFalse(d.onReading(3 * g, 0f, 0f, 1_100))
        assertTrue(d.onReading(3 * g, 0f, 0f, 1_300))
        // Still shaking right after: not another shake yet.
        assertFalse(d.onReading(3 * g, 0f, 0f, 1_600))
        assertFalse(d.onReading(3 * g, 0f, 0f, 1_900))
        assertFalse(d.onReading(3 * g, 0f, 0f, 3_400))
        assertTrue(d.onReading(3 * g, 0f, 0f, 3_700))
    }

    @Test fun `gentle movement stays under the threshold`() {
        val d = ShakeDetector()
        val g = ShakeDetector.GRAVITY
        assertEquals(1f, ShakeDetector.gForce(0f, 0f, g), 0.001f)
        var t = 0L
        repeat(50) {
            assertFalse(d.onReading(g, g, g * 0.5f, t))
            t += 100
        }
    }

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, ZoneOffset.UTC)
    private fun millis(t: ZonedDateTime) = t.toInstant().toEpochMilli()

    @Test fun `a paused player moves to another device's position, but not to its own echo`() {
        assertEquals(RemotePickup.Action.Seek, RemotePickup.decide(finished = false, msSinceLocalChange = 60_000, moveSeconds = 300.0))
        // Just paused or moved here: this device's position wins.
        assertEquals(RemotePickup.Action.None, RemotePickup.decide(finished = false, msSinceLocalChange = 1_000, moveSeconds = 300.0))
        // About where it already is (the echo of its own last sync).
        assertEquals(RemotePickup.Action.None, RemotePickup.decide(finished = false, msSinceLocalChange = 60_000, moveSeconds = 0.5))
    }

    @Test fun `a book finished on another device isn't saved back over by the paused player`() {
        assertEquals(RemotePickup.Action.KeepRemote, RemotePickup.decide(finished = true, msSinceLocalChange = 60_000, moveSeconds = 3_000.0))
        assertEquals(RemotePickup.Action.KeepRemote, RemotePickup.decide(finished = true, msSinceLocalChange = 1_000, moveSeconds = 3_000.0))
    }
}

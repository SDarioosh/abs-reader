package com.absreader.cast

import com.absreader.audio.AudioTimeline
import com.absreader.audio.ChapterSpan
import com.absreader.audio.TrackSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastHandoverTest {
    private val chapters = listOf(ChapterSpan(0.0, 1000.0, "One"), ChapterSpan(1000.0, 3000.0, "Two"))

    /** A download on the phone: one file for the whole book. */
    private val phone = AudioTimeline(listOf(TrackSpan(0.0, 3000.0)), chapters)

    /** The server's files, as the receiver plays them. */
    private val receiver = AudioTimeline(listOf(TrackSpan(0.0, 1200.0), TrackSpan(1200.0, 900.0), TrackSpan(2100.0, 900.0)), chapters)

    @Test fun `the phone's position lands on the receiver's file that holds it`() {
        val target = CastHandover.move(phone, 0, 1_500_250, receiver)
        assertEquals(1500.25, target.position, 1e-6)
        assertEquals(1, target.index)
        assertEquals(300_250L, target.offsetMs)
    }

    @Test fun `the receiver's position comes back to the phone`() {
        val target = CastHandover.move(receiver, 2, 450_000, phone)
        assertEquals(2550.0, target.position, 1e-6)
        assertEquals(0, target.index)
        assertEquals(2_550_000L, target.offsetMs)
    }

    @Test fun `a round trip keeps the position`() {
        for (seconds in listOf(0.0, 1199.5, 1200.0, 2099.5, 2999.0)) {
            val there = CastHandover.at(seconds, receiver)
            val back = CastHandover.move(receiver, there.index, there.offsetMs, phone)
            assertEquals(seconds, back.position, 0.001)
        }
    }

    @Test fun `positions past either end are held to the book`() {
        assertEquals(CastHandover.Target(0.0, 0, 0L), CastHandover.at(-5.0, receiver))
        assertEquals(CastHandover.Target(3000.0, 2, 900_000L), CastHandover.at(4000.0, receiver))
    }

    @Test fun `speeds are held to what a receiver plays`() {
        assertEquals(2f, CastHandover.speed(3f))
        assertEquals(0.5f, CastHandover.speed(0.25f))
        assertEquals(1.25f, CastHandover.speed(1.25f))
        assertTrue(CastHandover.limited(2.5f))
        assertFalse(CastHandover.limited(2f))
        assertFalse(CastHandover.limited(0.5f))
    }

    @Test fun `a receiver that stopped near the end has finished the book`() {
        assertTrue(CastHandover.finished(2996.0, 3000.0))
        assertFalse(CastHandover.finished(2900.0, 3000.0))
        assertFalse(CastHandover.finished(0.0, 0.0))
    }
}

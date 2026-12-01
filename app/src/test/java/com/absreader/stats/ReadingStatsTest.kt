package com.absreader.stats

import com.absreader.data.db.ReadingSessionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class ReadingSessionTrackerTest {
    private val min = 60_000L

    @Test fun `counts time between page turns`() {
        val t = ReadingSessionTracker("a", "i")
        t.start(0, 0.1)
        assertNull(t.onPageTurn(1 * min, 0.11))
        assertNull(t.onPageTurn(2 * min, 0.12))
        val s = t.stop(3 * min)!!
        assertEquals(3 * min, s.durationMs)
        assertEquals(2, s.pagesTurned)
        assertEquals(0.1, s.startProgress, 0.0)
        assertEquals(0.12, s.endProgress, 0.0)
    }

    @Test fun `long silence splits the session and caps idle time`() {
        val t = ReadingSessionTracker("a", "i", maxGapMs = 3 * min)
        t.start(0, 0.0)
        t.onPageTurn(2 * min, 0.1)
        val first = t.onPageTurn(60 * min, 0.2)
        assertNotNull(first)
        assertEquals(5 * min, first!!.durationMs) // 2 min reading + 3 min grace
        val second = t.stop(62 * min)!!
        assertEquals(2 * min, second.durationMs)
        assertEquals(60 * min, second.startedAt)
    }

    @Test fun `stop caps time since last page`() {
        val t = ReadingSessionTracker("a", "i", maxGapMs = 3 * min)
        t.start(0, 0.0)
        assertEquals(3 * min, t.stop(45 * min)!!.durationMs)
    }

    @Test fun `very short sessions are dropped`() {
        val t = ReadingSessionTracker("a", "i")
        t.start(0, 0.0)
        assertNull(t.stop(5_000))
    }
}

class ReadingStatsCalculatorTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 11, 30)

    private fun session(day: LocalDate, minutes: Long, pages: Int = 10): ReadingSessionEntity {
        val start = day.atTime(20, 0).toInstant(zone).toEpochMilli()
        return ReadingSessionEntity(0, "a", "i", start, start + minutes * 60_000, minutes * 60_000, pages, 0.0, 0.1)
    }

    @Test fun `empty history has seven zero days`() {
        val s = ReadingStatsCalculator.compute(emptyList(), today, zone)
        assertEquals(7, s.last7Days.size)
        assertEquals(today, s.last7Days.last().date)
        assertEquals(0, s.currentStreak)
    }

    @Test fun `streak counts back from today`() {
        val s = ReadingStatsCalculator.compute((0L..4).map { session(today.minusDays(it), 10) }, today, zone)
        assertEquals(5, s.currentStreak)
        assertEquals(5, s.longestStreak)
        assertEquals(10 * 60_000L, s.todayMs)
    }

    @Test fun `streak survives until today is over`() {
        val s = ReadingStatsCalculator.compute((1L..3).map { session(today.minusDays(it), 10) }, today, zone)
        assertEquals(3, s.currentStreak)
    }

    @Test fun `a missed day breaks the streak but not the record`() {
        val sessions = (3L..9).map { session(today.minusDays(it), 5) } + session(today, 5)
        val s = ReadingStatsCalculator.compute(sessions, today, zone)
        assertEquals(1, s.currentStreak)
        assertEquals(7, s.longestStreak)
    }

    @Test fun `days under a minute don't count toward streaks`() {
        val s = ReadingStatsCalculator.compute(listOf(session(today, 0), session(today.minusDays(1), 10)), today, zone)
        assertEquals(1, s.currentStreak)
    }

    @Test fun `totals and averages`() {
        val sessions = listOf(session(today, 30, 12), session(today, 30, 8), session(today.minusDays(10), 60, 5))
        val s = ReadingStatsCalculator.compute(sessions, today, zone)
        assertEquals(120 * 60_000L, s.totalMs)
        assertEquals(60 * 60_000L, s.averagePerReadingDayMs)
        assertEquals(25, s.pagesTurned)
        assertEquals(3, s.sessions)
    }

    @Test fun `formats durations`() {
        assertEquals("<1 min", ReadingStatsCalculator.formatDuration(30_000))
        assertEquals("45 min", ReadingStatsCalculator.formatDuration(45 * 60_000L))
        assertEquals("2 h 5 min", ReadingStatsCalculator.formatDuration(125 * 60_000L))
    }
}

class MidnightSplitTest {
    private val zone = java.time.ZoneId.of("Europe/Berlin")
    private val min = 60_000L

    private fun session(start: java.time.ZonedDateTime, minutes: Long, durationMs: Long = minutes * min) = ReadingSessionEntity(
        accountId = "a", itemId = "i", startedAt = start.toInstant().toEpochMilli(),
        endedAt = start.plusMinutes(minutes).toInstant().toEpochMilli(), durationMs = durationMs,
        pagesTurned = 10, startProgress = 0.0, endProgress = 0.1,
    )

    @Test fun `a session across midnight counts on both days`() {
        val start = java.time.ZonedDateTime.of(2026, 3, 10, 23, 30, 0, 0, zone)
        val stats = ReadingStatsCalculator.compute(listOf(session(start, 60)), LocalDate.of(2026, 3, 11), zone)
        assertEquals(30 * min, stats.todayMs)
        assertEquals(30 * min, stats.last7Days.first { it.date == LocalDate.of(2026, 3, 10) }.durationMs)
        assertEquals(60 * min, stats.totalMs)
        assertEquals(2, stats.currentStreak)
    }

    @Test fun `parts add up exactly over a DST change`() {
        // 29 March 2026: clocks go forward in Berlin.
        val start = java.time.ZonedDateTime.of(2026, 3, 28, 22, 0, 0, 0, zone)
        val parts = ReadingStatsCalculator.splitByDay(session(start, 240, durationMs = 123_457), zone)
        assertEquals(123_457L, parts.values.sum())
        assertEquals(setOf(LocalDate.of(2026, 3, 28), LocalDate.of(2026, 3, 29)), parts.keys)
    }
}

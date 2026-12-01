package com.absreader.stats

import com.absreader.data.db.ReadingSessionEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class DayTotal(val date: LocalDate, val durationMs: Long)

data class ReadingStats(
    val totalMs: Long = 0,
    val todayMs: Long = 0,
    val last7Days: List<DayTotal> = emptyList(),
    val currentStreak: Int = 0,
    val longestStreak: Int = 0,
    val averagePerReadingDayMs: Long = 0,
    val pagesTurned: Int = 0,
    val sessions: Int = 0,
)

object ReadingStatsCalculator {
    /** A day counts toward a streak with at least this much reading. */
    const val STREAK_MIN_MS = 60_000L

    fun compute(sessions: List<ReadingSessionEntity>, today: LocalDate, zone: ZoneId): ReadingStats {
        if (sessions.isEmpty()) {
            return ReadingStats(last7Days = (6 downTo 0).map { DayTotal(today.minusDays(it.toLong()), 0) })
        }
        val perDay = HashMap<LocalDate, Long>()
        for (session in sessions) {
            for ((day, ms) in splitByDay(session, zone)) perDay[day] = (perDay[day] ?: 0) + ms
        }
        val readingDays = perDay.filterValues { it >= STREAK_MIN_MS }.keys

        // A streak still counts if today has no reading yet but yesterday did.
        var current = 0
        var day = if (today in readingDays) today else today.minusDays(1)
        while (day in readingDays) {
            current++
            day = day.minusDays(1)
        }

        var longest = 0
        var run = 0
        var previous: LocalDate? = null
        for (d in readingDays.sorted()) {
            run = if (previous != null && previous.plusDays(1) == d) run + 1 else 1
            longest = maxOf(longest, run)
            previous = d
        }

        val total = sessions.sumOf { it.durationMs }
        return ReadingStats(
            totalMs = total,
            todayMs = perDay[today] ?: 0,
            last7Days = (6 downTo 0).map { offset ->
                val d = today.minusDays(offset.toLong())
                DayTotal(d, perDay[d] ?: 0)
            },
            currentStreak = current,
            longestStreak = longest,
            averagePerReadingDayMs = if (perDay.isEmpty()) 0 else total / perDay.size,
            pagesTurned = sessions.sumOf { it.pagesTurned },
            sessions = sessions.size,
        )
    }

    /**
     * Spreads a session's reading time over the local days it spans, in proportion to wall-clock
     * time. A session from 23:30 to 00:30 counts half on each day instead of all on the first,
     * which also broke streaks for late-night readers.
     */
    internal fun splitByDay(session: ReadingSessionEntity, zone: ZoneId): Map<LocalDate, Long> {
        val start = Instant.ofEpochMilli(session.startedAt).atZone(zone)
        val end = Instant.ofEpochMilli(maxOf(session.endedAt, session.startedAt)).atZone(zone)
        val firstDay = start.toLocalDate()
        if (end.toLocalDate() == firstDay || session.endedAt <= session.startedAt) return mapOf(firstDay to session.durationMs)
        val span = (session.endedAt - session.startedAt).toDouble()
        val result = LinkedHashMap<LocalDate, Long>()
        var assigned = 0L
        var day = firstDay
        var from = session.startedAt
        while (true) {
            val nextMidnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            if (nextMidnight >= session.endedAt) {
                result[day] = session.durationMs - assigned // remainder, so the parts add up exactly
                break
            }
            val part = (session.durationMs * ((nextMidnight - from) / span)).toLong()
            result[day] = part
            assigned += part
            from = nextMidnight
            day = day.plusDays(1)
        }
        return result
    }

    fun formatDuration(ms: Long): String {
        val minutes = ms / 60_000
        return when {
            minutes < 1 -> "<1 min"
            minutes < 60 -> "$minutes min"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
    }
}

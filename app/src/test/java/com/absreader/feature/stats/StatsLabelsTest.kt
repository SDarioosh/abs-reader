package com.absreader.feature.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsLabelsTest {
    @Test fun `streaks are singular for one day`() {
        assertEquals("0 days", days(0))
        assertEquals("1 day", days(1))
        assertEquals("12 days", days(12))
    }
}

package com.dincer552.dyssh.cost

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

class AzureCostTimeframesTest {
    @Test
    fun lastFourMonthsIncludesCurrentAndThreePreviousMonthsAcrossYearBoundary() {
        assertEquals(
            listOf(YearMonth.of(2026, 1), YearMonth.of(2025, 12), YearMonth.of(2025, 11), YearMonth.of(2025, 10)),
            AzureCostTimeframes.lastFourMonths(LocalDate.of(2026, 1, 5))
        )
    }

    @Test
    fun monthRangeCoversWholeCompletedMonthIncludingLeapDay() {
        assertEquals(
            "2024-02-01T00:00:00Z" to "2024-02-29T23:59:59Z",
            AzureCostTimeframes.monthRange(YearMonth.of(2024, 2), Instant.parse("2024-03-01T00:00:00Z"))
        )
    }

    @Test
    fun currentMonthRangeStopsAtCurrentInstant() {
        assertEquals(
            "2026-11-01T00:00:00Z" to "2026-11-30T18:00:00Z",
            AzureCostTimeframes.monthRange(YearMonth.of(2026, 11), Instant.parse("2026-11-30T18:00:00Z"))
        )
    }
}

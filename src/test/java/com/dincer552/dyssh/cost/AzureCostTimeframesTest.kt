package com.dincer552.dyssh.cost

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class AzureCostTimeframesTest {
    @Test
    fun previousMonthRangeHandlesMonthAndYearBoundaries() {
        assertEquals(
            "2026-10-01T00:00:00Z" to "2026-10-31T23:59:59Z",
            AzureCostTimeframes.previousMonthRange(LocalDate.of(2026, 11, 30))
        )
        assertEquals(
            "2025-12-01T00:00:00Z" to "2025-12-31T23:59:59Z",
            AzureCostTimeframes.previousMonthRange(LocalDate.of(2026, 1, 5))
        )
        assertEquals(
            "2024-02-01T00:00:00Z" to "2024-02-29T23:59:59Z",
            AzureCostTimeframes.previousMonthRange(LocalDate.of(2024, 3, 1))
        )
    }
}

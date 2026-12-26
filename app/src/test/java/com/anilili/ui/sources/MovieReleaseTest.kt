package com.anilili.ui.sources

import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class MovieReleaseTest {
    @Test fun timestampsUseViewerZoneWhileCalendarDatesKeepTheirDay() {
        val west = ZoneOffset.ofHours(-5)
        val previous = LocalDate.of(2023, 12, 31)
        assertEquals(previous, movieReleaseDay("1704067200000", west))
        assertEquals(previous, movieReleaseDay("1704067200", west))
        assertEquals(previous, movieReleaseDay("2024-01-01T00:00:00Z", west))
        assertEquals(LocalDate.of(2024, 1, 1), movieReleaseDay("2024-01-01", west))
    }

    @Test fun missingAmbiguousAndInvalidDatesDoNotInventARelease() {
        listOf(null, "", "0", "unknown", "2/3/2025", "2025-02-29", "20250101").forEach {
            assertNull(movieReleaseDay(it, ZoneOffset.UTC))
        }
    }
}

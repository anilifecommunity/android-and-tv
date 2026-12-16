package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class ReaderSpreadsTest {
    @Test fun pinnedSequentialRtlOddAndWideSpreadsKeepRealPageOrder() {
        assertTrue(readerPageSpreads(0, false).isEmpty())
        assertEquals(listOf(listOf(0)), readerPageSpreads(1, false))
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4)), readerPageSpreads(5, false))
        assertEquals(listOf(listOf(1, 0), listOf(3, 2), listOf(4)), readerPageSpreads(5, true))
        assertEquals(listOf(listOf(0), listOf(1), listOf(2, 3), listOf(4)), readerPageSpreads(5, false, setOf(1)))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3)), readerPageSpreads(4, false, setOf(2)))
        for (count in 0..21) for (rtl in listOf(false, true)) {
            val pages = readerPageSpreads(count, rtl).flatten()
            assertEquals((0 until count).toList(), pages.sorted()); assertEquals(count, pages.distinct().size)
        }
        for (count in listOf(-1, 2001, Int.MAX_VALUE)) {
            try { readerPageSpreads(count, false); fail("Unbounded page count accepted") } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun turnsAndPhysicalFocusNeverPersistASpreadIndexOrReverseChapterOrder() {
        val spreads = readerPageSpreads(5, true)
        assertNull(readerSpreadTurn(spreads, 0, -1)); assertNull(readerSpreadTurn(spreads, 4, 1))
        assertNull(readerSpreadTurn(spreads, 99, 1))
        assertEquals(3, readerSpreadTurn(spreads, 0, 1)); assertEquals(3, readerSpreadTurn(spreads, 1, 1))
        assertEquals(1, readerSpreadTurn(spreads, 2, -1)); assertEquals(4, readerSpreadTurn(spreads, 3, 1))
        assertEquals(0, readerSpreadNeighbor(spreads[0], 1, true))
        assertEquals(1, readerSpreadNeighbor(spreads[0], 0, false))
        assertNull(readerSpreadNeighbor(spreads[0], 1, false))
    }
    @Test fun partialFailedOrInvalidSidesCannotAdvanceProgressAndRtlUsesHighestRealPage() {
        val pages = listOf(3, 2)
        assertNull(readerSpreadPosition(pages, emptyMap()))
        assertNull(readerSpreadPosition(pages, mapOf(3 to 1.0)))
        assertNull(readerSpreadPosition(pages, mapOf(3 to 1.0, 2 to Double.NaN)))
        assertEquals(3 to .4, readerSpreadPosition(pages, mapOf(3 to .4, 2 to 1.0)))
        assertEquals(4 to 1.0, readerSpreadPosition(listOf(4), mapOf(4 to 1.0)))
    }
    @Test fun twoSidesShareTheExistingWholeReaderAllowanceOnEveryRamPolicy() {
        val mib = 1024L * 1024
        for (conservative in listOf(false, true)) for (tv in listOf(false, true)) for (heap in listOf(128L, 256L, 8000L)) {
            val single = sourceTileMemoryBudget(heap * mib, tv, conservative, 1920, 1080)
            val side = sourceTileMemoryBudget(heap * mib, tv, conservative, 960, 1080, slots = 2)
            assertTrue(side > 0); assertTrue(side * 2 <= single)
            assertTrue(side * 2 <= if (conservative) 16 * mib else 32 * mib)
        }
        try { sourceTileMemoryBudget(256 * mib, false, false, 960, 1080, slots = 3); fail("Unbounded sides accepted") }
        catch (_: IllegalArgumentException) { }
    }
}

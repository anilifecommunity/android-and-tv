package com.anilili.ui.home

import org.junit.Assert.*
import org.junit.Test

class HomePagingTest {
    @Test fun `unmeasured empty and distant rails do not demand a page`() {
        assertFalse(catalogueNearEnd(-1, 20))
        assertFalse(catalogueNearEnd(0, 0))
        assertFalse(catalogueNearEnd(16, 20))
        assertTrue(catalogueNearEnd(17, 20))
        assertTrue(catalogueNearEnd(20, 20)) // the manual retry tail can be visible too
        assertTrue(catalogueNearEnd(0, 2))
        assertFalse(catalogueNearEnd(19, 20, 0))
        assertFalse(catalogueNearEnd(0, Int.MAX_VALUE))
    }

    @Test fun `scrolled expanded content keeps its owner and next row admitted`() {
        val drawn = listOf(HomeRow.CONTINUE, HomeRow.NEWEST, HomeRow.MOVIES, HomeRow.TOP_RATED, HomeRow.UPCOMING)
        for (key in listOf(expandedHomeChunkKey(HomeRow.MOVIES, 451), expandedHomeFooterKey(HomeRow.MOVIES))) {
            assertEquals(setOf(HomeRow.MOVIES, HomeRow.TOP_RATED), homeRowsNearViewport(drawn, setOf(key)))
        }
        assertEquals(setOf(HomeRow.NEWEST, HomeRow.MOVIES, HomeRow.TOP_RATED),
            homeRowsNearViewport(drawn, setOf("newest", expandedHomeChunkKey(HomeRow.MOVIES, 451))))
        assertNull(homeRowForViewportKey("home-grid:movies:not-an-id"))
        assertNull(homeRowForViewportKey("home-more:missing"))
        assertNull(homeRowForViewportKey(451))
    }

    @Test fun `tour and collapse indices include grid chunks in the current custom order`() {
        val rows = listOf(HomeRow.MOVIES, HomeRow.BECAUSE, HomeRow.TRENDING, HomeRow.FOR_YOU)
        assertEquals(1, homeRowListIndex(rows, HomeRow.MOVIES, HomeRow.MOVIES, 7, 3))
        assertEquals(6, homeRowListIndex(rows, HomeRow.BECAUSE, HomeRow.MOVIES, 7, 3))
        assertEquals(8, homeRowListIndex(rows, HomeRow.FOR_YOU, HomeRow.MOVIES, 7, 3))
        assertEquals(2, homeRowListIndex(rows, HomeRow.BECAUSE, null, 7, 3))
        assertEquals(2, homeRowListIndex(rows, HomeRow.BECAUSE, HomeRow.MOVIES, 0, 3))
        assertNull(homeRowListIndex(rows, HomeRow.UPCOMING, HomeRow.MOVIES, 7, 3))
    }

    @Test fun `append keeps existing grid anchors and incomplete final rows remain reachable`() {
        val ids = listOf(451, 98, 700, 22, 300)
        val appended = ids + listOf(19, 270, 12)
        fun anchors(mediaIds: List<Int>) = (0 until expandedHomeChunkCount(mediaIds.size, 3))
            .map { expandedHomeChunkKey(HomeRow.MOVIES, mediaIds[it * 3]) }
        assertEquals(anchors(ids), anchors(appended).take(2))
        assertEquals(3, anchors(appended).size)
        assertNotEquals(expandedHomeChunkKey(HomeRow.MOVIES, 451), expandedHomeChunkKey(HomeRow.NEWEST, 451))
        assertEquals(0, expandedHomeChunkCount(0, 3))
        assertEquals(715827883, expandedHomeChunkCount(Int.MAX_VALUE, 3))
    }
}

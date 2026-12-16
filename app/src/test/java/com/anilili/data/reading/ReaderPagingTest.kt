package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class ReaderPagingTest {
    @Test fun tallDetectionUsesThePinnedThresholdAndHonorsExplicitTitleDirectionAndOptOut() {
        val defaults = ReaderPreferenceState()
        assertEquals("ltr", readerImageMode(defaults, 100, 249))
        assertEquals("webtoon", readerImageMode(defaults, 100, 250))
        assertEquals("ltr", readerImageMode(defaults))
        assertEquals("ltr", readerImageMode(defaults.copy(modeOverride = "ltr"), 100, 1000))
        val disabled = ReaderPreferences(buildJsonObject { put("autoWebtoon", false) })
        assertEquals("ltr", readerImageMode(ReaderPreferenceState(effective = disabled), 100, 1000))
        val vertical = ReaderPreferences(buildJsonObject { put("readingMode", "vertical") })
        assertEquals("vertical", readerImageMode(ReaderPreferenceState(effective = vertical), 100, 1000))
    }
    @Test fun croppedOriginsAreRealPageEdgesForHorizontalAndVerticalSwipes() {
        val content = SourceContentRect(100, 200, 900, 1800)
        val top = SourceTileViewport(1000, 2000, 400, 400, 1.0, content = content)
        assertEquals(-1, readerSwipeStep("ltr", top, 300.0, 0.0, 150.0))
        assertEquals(-1, readerSwipeStep("vertical_paged", top, 0.0, 300.0, 150.0))
        assertNull(readerSwipeStep("vertical_paged", top.shift(0.0, -400.0), 0.0, 300.0, 150.0))
        val bottom = top.shift(0.0, -10_000.0)
        assertEquals(1, readerSwipeStep("vertical_paged", bottom, 0.0, -300.0, 150.0))
    }
    private val wholePage = SourceTileViewport(1000, 1000, 1000, 1000, 1.0)

    @Test fun horizontalPagesFollowDirectionWithoutReorderingSourceIdentity() {
        assertEquals(1, readerSwipeStep("ltr", wholePage, -300.0, 20.0, 150.0))
        assertEquals(-1, readerSwipeStep("ltr", wholePage, 300.0, -20.0, 150.0))
        assertEquals(-1, readerSwipeStep("rtl", wholePage, -300.0, 20.0, 150.0))
        assertEquals(1, readerSwipeStep("rtl", wholePage, 300.0, -20.0, 150.0))
        assertEquals(1, readerHorizontalPageStep("ltr", true))
        assertEquals(-1, readerHorizontalPageStep("rtl", true))
    }

    @Test fun panInsideAZoomedPageDoesNotBecomeAnAccidentalPageTurn() {
        val middle = SourceTileViewport(4000, 4000, 1000, 1000, 1.0, 1500.0, 1500.0)
        assertNull(readerSwipeStep("ltr", middle, -600.0, 0.0, 150.0))
        assertNull(readerSwipeStep("vertical_paged", middle, 0.0, -600.0, 150.0))
        assertNull(readerSwipeStep("ltr", wholePage, -149.0, 0.0, 150.0))
        assertNull(readerSwipeStep("ltr", wholePage, -300.0, 300.0, 150.0))
        val right = SourceTileViewport(4000, 4000, 1000, 1000, 1.0, 3000.0)
        assertEquals(1, readerSwipeStep("ltr", right, -300.0, 0.0, 150.0))
    }

    @Test fun verticalPagesTurnOnlyWhenTheGestureStartsAtTheRelevantEdge() {
        val top = SourceTileViewport(1000, 5000, 1000, 1000, 1.0)
        val bottom = SourceTileViewport(1000, 5000, 1000, 1000, 1.0, top = 4000.0)
        assertNull(readerSwipeStep("vertical_paged", top, 0.0, -300.0, 150.0))
        assertEquals(-1, readerSwipeStep("vertical_paged", top, 0.0, 300.0, 150.0))
        assertEquals(1, readerSwipeStep("vertical_paged", bottom, 0.0, -300.0, 150.0))
        assertNull(readerSwipeStep("vertical_paged", bottom, 300.0, -200.0, 150.0))
    }
}

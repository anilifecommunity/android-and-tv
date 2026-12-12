package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class SourceStripLayoutTest {
    private fun ids(count: Int) = (0 until count).map { "image-sha256-" + it.toString(16).padStart(64, '0') }

    @Test fun aBoundedThreeChapterWindowKeepsBandIdentitiesWhenItsFirstChapterIsEvicted() {
        val keys = ids(6000)
        val before = SourceStripLayout(keys, mapOf(2000 to SourceStripShape(100, 700)), 100, 200)
        val after = SourceStripLayout(keys.drop(2000), mapOf(0 to SourceStripShape(100, 700)), 100, 200)
        assertEquals(before.band(2000).key, after.band(0).key)
        assertEquals(before.itemFor(2000, 0.6).second, after.itemFor(0, 0.6).second)
        try { SourceStripLayout(ids(6001), emptyMap(), 100, 200); fail("Unbounded chapter window") } catch (_: IllegalArgumentException) { }
    }

    @Test fun longAndShortPagesHaveContiguousSourceRowsWithoutInflatedPageHeights() {
        val shapes = mapOf(0 to SourceStripShape(100, 1050), 1 to SourceStripShape(200, 10))
        val strip = SourceStripLayout(ids(2), shapes, 200, 400)
        val bands = (0 until strip.size).map(strip::band)
        assertEquals(listOf(400, 400, 400, 400, 400, 100, 10), bands.map { it.height })
        val first = bands.filter { it.page == 0 }
        assertEquals(0, first.first().content!!.top); assertEquals(1050, first.last().content!!.bottom)
        first.zipWithNext().forEach { (a, b) -> assertEquals(a.content!!.bottom, b.content!!.top) }
        assertEquals(bands.size, bands.map { it.key }.distinct().size)
        assertEquals(2, bands.count { it.last })
    }

    @Test fun opaquePageAnchorsSurviveUnknownPrecedingShapesCropAndZoom() {
        val pageIds = ids(3)
        val shape = SourceStripShape(1000, 5000, SourceContentRect(100, 200, 900, 4800))
        val known = SourceStripLayout(pageIds, mapOf(1 to shape), 400, 800)
        val measured = SourceStripLayout(pageIds, mapOf(0 to SourceStripShape(100, 10000), 1 to shape), 400, 800)
        for (fraction in listOf(0.0, 0.25, 0.7, 1.0)) {
            val (a, offsetA) = known.itemFor(1, fraction)
            val (b, offsetB) = measured.itemFor(1, fraction)
            assertEquals(known.band(a).key, measured.band(b).key); assertEquals(offsetA, offsetB)
            assertEquals(fraction, measured.fractionAt(b, offsetB), 0.001)
            val zoomed = SourceStripLayout(pageIds, mapOf(1 to shape), 400, 800, 2.0)
            val (c, offsetC) = zoomed.itemFor(1, fraction)
            assertEquals(fraction, zoomed.fractionAt(c, offsetC), 0.001)
        }
        assertNull(known.band(0).content)
        assertEquals(0.0, known.fractionAt(0, 99), 0.0)
    }

    @Test fun manyShortRowsShareTheAllowanceWithTransitionHeadroom() {
        val strip = SourceStripLayout(ids(2000), (0 until 2000).associateWith { SourceStripShape(1000, 1) }, 1000, 1000)
        val allowance = 16 * 1024 * 1024
        assertTrue((0 until 1000).sumOf { strip.bitmapBudget(allowance, strip.band(it).height).toLong() } <= allowance / 2)
        assertEquals(1.0, strip.fractionAt(0, 0), 0.0)
        val full = SourceStripLayout(ids(1), mapOf(0 to SourceStripShape(1000, 3000)), 1000, 1000)
        assertEquals(allowance / 6, full.bitmapBudget(allowance, 1000))
        assertTrue(full.bitmapBudget(allowance, 1000) * 3 <= allowance / 2)
    }

    @Test fun pinchKeepsTheActualSourcePointUnderTheFingerAfterReflow() {
        val shapes = mapOf(0 to SourceStripShape(1000, 10000))
        val before = SourceStripLayout(ids(1), shapes, 500, 800)
        val anchor = requireNotNull(before.sourceAnchor(2, 180.0, 300.0))
        val after = SourceStripLayout(ids(1), shapes, 500, 800, 2.5)
        val (index, offset) = after.itemAtSource(anchor)
        val band = after.band(index)
        val scale = 500 * 2.5 / 1000
        assertEquals(anchor.sourceY, band.content!!.top + (offset + anchor.screenY) / scale, 1.0 / scale)
        assertEquals(0, after.itemAtSource(SourceStripAnchor(0, 0.0, 300.0)).first)
        assertEquals(-300, after.itemAtSource(SourceStripAnchor(0, 0.0, 300.0)).second)
    }

    @Test fun invalidGeometryFractionsAndAnExcessiveIndexFailBeforeRendering() {
        try { SourceStripLayout(ids(1), mapOf(0 to SourceStripShape(1, 1)), 60000, 1, 4.0); fail("Oversized native band") }
        catch (_: IllegalStateException) { }
        try { SourceStripLayout(ids(2), mapOf(0 to SourceStripShape(1, 100000), 1 to SourceStripShape(1, 100000)), 1000, 1000); fail("Unbounded index") }
        catch (_: IllegalStateException) { }
        for (fraction in listOf(-1.0, 1.1, Double.NaN)) {
            val strip = SourceStripLayout(ids(1), emptyMap(), 100, 100)
            try { strip.itemFor(0, fraction); fail("Invalid fraction") } catch (_: IllegalArgumentException) { }
        }
        try { SourceStripShape(100, 100, SourceContentRect(0, 0, 101, 100)); fail("Crop escapes image") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun theCounterUsesRealVisiblePageFractionsWithStableTiesAndNoPlaceholderVotes() {
        val strip = SourceStripLayout(ids(3), mapOf(0 to SourceStripShape(100, 1000), 1 to SourceStripShape(100, 100)), 100, 200)
        assertEquals(1, strip.mostVisiblePage(mapOf(4 to 100, 5 to 100)))
        assertEquals(0, strip.mostVisiblePage(mapOf(0 to 50, 5 to 5)))
        assertNull(strip.mostVisiblePage(mapOf(6 to 100)))
        assertNull(strip.mostVisiblePage(emptyMap()))
    }
}

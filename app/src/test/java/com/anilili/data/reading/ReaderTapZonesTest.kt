package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class ReaderTapZonesTest {
    @Test fun defaultsMirrorOnlyPagingAndResolveEveryPinnedMode() {
        val paged = ReaderTapLayout.default(false)
        assertEquals(ReaderTapAction.prevPage, paged.actionAt(.1, .1))
        assertEquals(ReaderTapAction.nextPage, paged.actionAt(.1, .1, true))
        assertEquals(ReaderTapAction.toggleMenu, paged.actionAt(.5, .5, true))
        assertEquals(ReaderTapAction.nextPage, paged.actionAt(.9, .9))
        val scroll = ReaderTapLayout.default(true)
        assertEquals(ReaderTapAction.scrollUp, scroll.actionAt(.5, .1, true))
        assertEquals(ReaderTapAction.toggleMenu, scroll.actionAt(.5, .5))
        assertEquals(ReaderTapAction.scrollDown, scroll.actionAt(.5, .9, true))
        for (mode in listOf("vertical", "webtoon", "vertical_paged", "scroll")) assertTrue(ReaderTapLayout.scrolls(mode))
        for (mode in listOf("ltr", "rtl", "nonsense")) assertFalse(ReaderTapLayout.scrolls(mode))
    }
    @Test fun customizationRoundTripsAndOverlapsResolveLast() {
        val custom = ReaderTapLayout.default(false).withAction(0, ReaderTapAction.prevChapter)
        val back = ReaderTapLayout.decode(custom.encode(), false)
        assertEquals(ReaderTapAction.prevChapter, back.actionAt(.1, .1, true))
        assertEquals(ReaderTapAction.nextPage, back.actionAt(.9, .9))
        val overlap = ReaderTapLayout(listOf(ReaderTapZone(0.0, 0.0, 1.0, 1.0, ReaderTapAction.none),
            ReaderTapZone(0.0, 0.0, .5, 1.0, ReaderTapAction.nextChapter)))
        assertEquals(ReaderTapAction.nextChapter, overlap.actionAt(.2, .5))
        assertEquals(ReaderTapAction.none, overlap.actionAt(.8, .5))
    }
    @Test fun corruptEmptyInvalidAndOversizedLayoutsFallBackWithoutCrashing() {
        for (raw in listOf(null, "", "bad json", "{}", "[]", "{\"zones\":[]}", "x".repeat(8193),
            "{\"zones\":[{\"l\":0.5,\"t\":0,\"r\":0.5,\"b\":1,\"a\":\"nextPage\"}]}"))
            assertEquals(ReaderTapAction.prevPage, ReaderTapLayout.decode(raw, false).actionAt(.1, .1))
        val unknown = "{\"zones\":[{\"l\":0,\"t\":0,\"r\":1,\"b\":1,\"a\":\"futureAction\"}]}"
        assertEquals(ReaderTapAction.none, ReaderTapLayout.decode(unknown, false).actionAt(.5, .5))
        for (hostile in listOf("[".repeat(500) + "0" + "]".repeat(500),
            "{\"zones\":[" + List(33) { "{\"l\":0,\"t\":0,\"r\":1,\"b\":1,\"a\":\"none\"}" }.joinToString(",") + "]}"))
            assertEquals(ReaderTapAction.prevPage, ReaderTapLayout.decode(hostile, false).actionAt(.1, .1))
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, -.1, 1.1)) {
            try { ReaderTapZone(value, 0.0, 1.0, 1.0, ReaderTapAction.none); fail("Invalid bounds accepted") } catch (_: IllegalArgumentException) { }
            assertEquals(ReaderTapAction.none, ReaderTapLayout.default(false).actionAt(value, .5))
        }
    }
    @Test fun dragsPinchesCancellationLongPressAndInvalidCoordinatesNeverBecomeTaps() {
        val gesture = ReaderTapGesture(8.0)
        gesture.begin(10.0, 20.0, 0); assertTrue(gesture.end(12.0, 21.0, 100))
        gesture.begin(10.0, 20.0, 0); gesture.move(100.0, 20.0, 1); assertFalse(gesture.end(10.0, 20.0, 100))
        gesture.begin(10.0, 20.0, 0); gesture.move(10.0, 20.0, 2); assertFalse(gesture.end(10.0, 20.0, 100))
        gesture.begin(10.0, 20.0, 0); gesture.cancel(); assertFalse(gesture.end(10.0, 20.0, 100))
        gesture.begin(10.0, 20.0, 0); assertFalse(gesture.end(10.0, 20.0, 501))
        gesture.begin(Double.NaN, 20.0, 0); assertFalse(gesture.end(10.0, 20.0, 100))
        gesture.begin(10.0, 20.0, 100); assertFalse(gesture.end(10.0, 20.0, 99))
    }
}

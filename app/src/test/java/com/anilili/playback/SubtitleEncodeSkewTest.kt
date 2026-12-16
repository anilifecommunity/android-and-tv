package com.anilili.playback

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class SubtitleEncodeSkewTest {
    @Test fun pinnedTimingPortsMatchTheirExactSourceAndAdaptedReceipts() {
        val ports = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("subtitleSkewPorts").jsonArray
        assertEquals(2, ports.size)
        ports.forEach { raw ->
            val entry = raw.jsonObject
            assertEquals(entry.getValue("adaptedSha256").jsonPrimitive.content,
                com.anilili.data.extensions.extensionSha256(java.io.File("../" + entry.getValue("target").jsonPrimitive.content).readBytes()))
        }
    }

    private val opening = "WEBVTT\n\n" +
        "00:00:02.570 --> 00:00:04.000\nA\n\n" +
        "00:00:31.300 --> 00:00:33.670\nB\n\n" +
        "00:02:05.800 --> 00:02:11.030\nClash!\n\n" +
        "00:02:19.400 --> 00:02:21.330\nC\n\n"

    @Test fun pinnedOpeningGapRefinementAndMarkerBlendRemainExact() {
        val gap = vttOpeningGapSeconds(opening)!!
        assertEquals(33.670, gap.first, .001); assertEquals(125.800, gap.second, .001)
        val refined = refineSubtitleSkewWithVttGap(opening, 135.0)!!
        assertEquals(9.2, refined.first, .01); assertEquals(125.8, refined.second, .001)
        assertTrue(materializeSubtitleSkew(opening, 13.0, 122.0).contains("00:02:16.900 --> 00:02:22.130"))
        assertTrue(materializeSubtitleSkew(opening, 13.0, 122.0).contains("00:00:31.300 --> 00:00:33.670"))
        assertNull(refineSubtitleSkewWithVttGap(opening, 126.0)); assertNull(refineSubtitleSkewWithVttGap(opening, 200.0))
    }

    @Test fun pinnedConditionalCueShiftPreservesPreOpeningTextAndSettings() {
        val input = "WEBVTT\n\ncue-id\n00:00:02.570 --> 00:00:04.000\n<i>Pre</i>\n\n" +
            "00:02:05.800 --> 00:02:11.030 line:90%\nPost\n\n"
        val output = applySubtitleSkewToText(input, 9.2, 125.8)
        assertTrue(output.contains("cue-id\n00:00:02.570 --> 00:00:04.000\n<i>Pre</i>"))
        assertTrue(output.contains("00:02:15.000 --> 00:02:20.230 line:90%\nPost"))
        assertEquals(input, applySubtitleSkewToText(input, .049, 0.0))
    }

    @Test fun commasNegativeClampAndThresholdBoundaryRemainSupported() {
        val srt = "1\n00:00:05,000 --> 00:00:06,000\nA\n\n2\n00:00:07,000 --> 00:00:08,000\nB\n"
        val output = applySubtitleSkewToText(srt, -10.0, 7.0)
        assertTrue(output.contains("00:00:05,000 --> 00:00:06,000"))
        assertTrue(output.contains("00:00:00,000 --> 00:00:00,000"))
        assertNull(vttOpeningGapSeconds(srt))
        for ((delta, after) in listOf(Double.NaN to 0.0, Double.POSITIVE_INFINITY to 0.0, 1.0 to -1.0, 1.0 to Double.NaN)) {
            try { applySubtitleSkewToText(srt, delta, after); fail("Invalid timing accepted") } catch (_: IllegalArgumentException) { }
        }
    }
}

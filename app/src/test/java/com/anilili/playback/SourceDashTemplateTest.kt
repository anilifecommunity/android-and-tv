package com.anilili.playback

import org.junit.Assert.*
import org.junit.Test

class SourceDashTemplateTest {
    private val token = "a".repeat(32)
    @Test fun opaqueReferenceRetainsOnlySupportedPlayerSubstitutions() {
        val template = SourceDashTemplate("https://cdn.example/private/\$RepresentationID\$/seg-\$Number%05d\$.m4s?token=private-fixture")
        assertEquals("t/$token/x\$RepresentationID\$/x\$Number%05d\$", template.reference(token))
        assertEquals("https://cdn.example/private/video/seg-00042.m4s?token=private-fixture", template.render(listOf("video", "00042"), setOf("video")))
        assertFalse(template.toString().contains("private"))
    }
    @Test fun escapedDollarsAndStaticQueryStayInPrivateRendering() {
        val template = SourceDashTemplate("init-\$\$literal\$\$.mp4?private=fixture")
        assertEquals("t/$token", template.reference(token))
        assertEquals("init-\$literal\$.mp4?private=fixture", template.render(emptyList(), emptySet()))
    }
    @Test fun repeatedFieldsCanUseDifferentPaddingButMustDescribeTheSameValue() {
        val template = SourceDashTemplate("\$Number\$/\$Number%03d\$/\$Bandwidth\$/\$Time\$")
        assertEquals("7/007/1080/123456789", template.render(listOf("7", "007", "1080", "123456789"), emptySet()))
        assertTrue(runCatching { template.render(listOf("7", "008", "1080", "123456789"), emptySet()) }.isFailure)
    }
    @Test fun traversalQueriesUnregisteredIdsAndOverflowCannotBecomeTemplateValues() {
        val template = SourceDashTemplate("\$RepresentationID\$/\$Number\$")
        for (id in listOf("../video", "video/segment", "video?host=fixture", "unregistered", "video%2fsegment", "video\u0000"))
            assertTrue(runCatching { template.render(listOf(id, "1"), setOf("video")) }.isFailure)
        for (number in listOf("-1", "+1", "01", "9223372036854775808", "1?x=y", "1/2", ""))
            assertTrue(runCatching { template.render(listOf("video", number), setOf("video")) }.isFailure)
    }
    @Test fun unsupportedOrOversizedFormatIsRejectedBeforeThePlayerSeesIt() {
        for (raw in listOf("\$Number", "\$SubNumber\$", "\$Number%0129d\$", "\$RepresentationID%03d\$", "\$Number%d\$", "\$Number%00d\$"))
            assertTrue(runCatching { SourceDashTemplate(raw) }.isFailure)
        assertTrue(runCatching { SourceDashTemplate("x".repeat(8193)) }.isFailure)
        assertTrue(runCatching { SourceDashTemplate("\$Number\$".repeat(17)) }.isFailure)
    }
    @Test fun captureCountAndFormattingRemainExact() {
        val template = SourceDashTemplate("\$Time%020d\$")
        assertEquals("00000000000000000042", template.render(listOf("00000000000000000042"), emptySet()))
        assertTrue(runCatching { template.render(listOf("42"), emptySet()) }.isFailure)
        assertTrue(runCatching { template.render(emptyList(), emptySet()) }.isFailure)
        assertTrue(runCatching { template.render(listOf("00000000000000000042", "1"), emptySet()) }.isFailure)
        assertTrue(runCatching { template.reference("foreign") }.isFailure)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun decimalHexAndEscapedTemplatesMatchTheActualBundledMedia3Formatter() {
        val raw = "https://cdn.example/\$RepresentationID\$/\$Number%05x\$/\$Number%05X\$/\$Bandwidth\$/\$Time\$/\$\$literal"
        val template = SourceDashTemplate(raw)
        val identifier = androidx.media3.exoplayer.dash.manifest.UrlTemplate.compile(template.reference(token)).buildUri("video", 42, 1080, 99)
        val captures = identifier.removePrefix("t/$token/").split('/').map { it.removePrefix("x") }
        val expected = androidx.media3.exoplayer.dash.manifest.UrlTemplate.compile(raw).buildUri("video", 42, 1080, 99)
        assertEquals(expected, template.render(captures, setOf("video")))
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun boundedLongPaddingAndImplicitDecimalConversionMatchMedia3() {
        val template = SourceDashTemplate("\$Number%099d\$/\$Time%05\$")
        val filled = androidx.media3.exoplayer.dash.manifest.UrlTemplate.compile(template.reference(token)).buildUri("v", 42, 1, 7)
        assertEquals("42".padStart(99, '0') + "/00007", template.render(filled.removePrefix("t/$token/").split('/').map { it.removePrefix("x") }, emptySet()))
    }
}

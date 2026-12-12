package com.anilili.data.reading

import com.anilili.data.extensions.SourcePageImage
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class ImageReadingAnchorTest {
    private fun image(url: String, vararg headers: String) = SourcePageImage(url, Headers.headersOf(*headers))

    @Test fun stripKeysSeparateChaptersProfilesSourcesAndConfigurationWithoutChangingProgressIds() {
        fun unit(id: String = "chapter-1", profile: String = "default", source: String = "source", config: String = "a".repeat(64)): SourceMediaUnit {
            val origin = MediaSourceRef("js", "repository", source, "show", IdentityProvenance("fixture"))
            val media = MediaRef(MediaKind.MANGA, origin.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = origin)
            return SourceMediaUnit(profile, config, media, id, "private-locator", "Chapter", "1", null, null, null, null, null, null, null)
        }
        val ids = sourcePageIds(listOf(image("https://example.test/1"), image("https://example.test/2")))
        val original = ids.toList()
        val keys = sourceStripPageIds(unit(), ids)
        assertEquals(keys.reversed(), sourceStripPageIds(unit(), ids.reversed()))
        assertTrue(keys.all(IMAGE_PAGE_ID::matches)); assertEquals(2, keys.distinct().size)
        for (other in listOf(unit(id = "chapter-2"), unit(profile = "other"), unit(source = "other"), unit(config = "b".repeat(64))))
            assertTrue(keys.intersect(sourceStripPageIds(other, ids).toSet()).isEmpty())
        assertEquals(original, ids); assertEquals(ids.first() to 0.4, parseImageReadingAnchor(imageReadingAnchor(ids.first(), 0.4)))
        assertFalse(keys.toString().contains("private-locator"))
        for (bad in listOf(emptyList(), listOf(ids.first(), ids.first()), listOf("private-locator"), List(2001) { ids.first() })) {
            try { sourceStripPageIds(unit(), bad); fail("Invalid chapter pages") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun resourceIdentitySurvivesOrderingButKeepsDuplicatesAndCredentialVariantsSeparate() {
        val first = image("https://example.test/1", "Referer", "https://example.test", "X-Source", "fixture")
        val second = image("https://example.test/2")
        val original = sourcePageIds(listOf(first, second, first))
        assertEquals(original.take(2).reversed(), sourcePageIds(listOf(second, first)))
        assertNotEquals(original[0], original[2])
        assertEquals(original[0], sourcePageIds(listOf(image(first.url, "x-source", "fixture", "referer", "https://example.test"))).single())
        assertNotEquals(original[0], sourcePageIds(listOf(image(first.url, "Referer", "other"))).single())
        assertTrue(original.all(IMAGE_PAGE_ID::matches))
        assertFalse(original.toString().contains("example.test"))
    }

    @Test fun headerGroupsCannotCollideWithHeaderValues() {
        val a = image("https://example.test", "a", "b", "a", "c", "a", "d")
        val b = image("https://example.test", "a", "b", "c", "d")
        assertNotEquals(sourcePageIds(listOf(a)), sourcePageIds(listOf(b)))
    }

    @Test fun opaqueAnchorsKeepExactFractionsAndRejectMalformedInput() {
        val id = "image-sha256-" + "a".repeat(64)
        for (fraction in listOf(0.0, 0.123456789, 0.95, 1.0)) assertEquals(id to fraction, parseImageReadingAnchor(imageReadingAnchor(id, fraction)))
        for (value in listOf(null, "", "$id@NaN", "$id@Infinity", "$id@1.1", "$id@-0.1", "$id@0.2@0.3", "https://example.test@0.5")) {
            assertNull(parseImageReadingAnchor(value))
        }
    }
}

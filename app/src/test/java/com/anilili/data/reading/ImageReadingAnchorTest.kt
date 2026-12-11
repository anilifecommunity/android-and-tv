package com.anilili.data.reading

import com.anilili.data.extensions.SourcePageImage
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class ImageReadingAnchorTest {
    private fun image(url: String, vararg headers: String) = SourcePageImage(url, Headers.headersOf(*headers))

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

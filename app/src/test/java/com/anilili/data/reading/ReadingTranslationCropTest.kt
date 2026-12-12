package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

class ReadingTranslationCropTest {
    @Test fun visibleFractionalCoordinatesRoundOutwardInsideTheActualCroppedPage() {
        val content = SourceContentRect(10, 200, 900, 5000)
        assertEquals(SourceContentRect(10, 200, 900, 5000), readingTranslationCrop(content, -100.0, 0.0, 2000.0, 9999.0))
        assertEquals(SourceContentRect(30, 600, 401, 1601), readingTranslationCrop(content, 30.4, 600.2, 400.1, 1600.1))
        assertNull(readingTranslationCrop(content, 0.0, 0.0, 1.0, 1.0))
        assertNull(readingTranslationCrop(content, 20.0, 300.0, 20.0, 400.0))
        assertNull(readingTranslationCrop(content, Double.NaN, 300.0, 20.0, 400.0))
        assertNull(readingTranslationCrop(content, 20.0, 300.0, Double.POSITIVE_INFINITY, 400.0))
    }
}

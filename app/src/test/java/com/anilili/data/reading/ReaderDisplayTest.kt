package com.anilili.data.reading

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReaderDisplayTest {
    @Test fun everyPinnedFitHasNativePhysicalPixelGeometry() {
        assertEquals(.5, readerFitScale("contain", 1000, 2000, 1000, 1000), 0.0)
        assertEquals(1.0, readerFitScale("width", 1000, 2000, 1000, 1000), 0.0)
        assertEquals(.5, readerFitScale("height", 1000, 2000, 1000, 1000), 0.0)
        assertEquals(1.0, readerFitScale("original", 1000, 2000, 1000, 1000), 0.0)
        assertEquals(1.0, readerFitScale("smart", 1000, 2000, 1000, 1000), 0.0)
        assertEquals(1.0, readerFitScale("smart", 2000, 1000, 1000, 1000), 0.0)
    }

    @Test fun filtersKeepAlphaAndTheDefaultSkipsTheMatrix() {
        assertNull(readerColorMatrix("none")); assertNull(readerColorMatrix("future"))
        val gray = readerColorMatrix("grayscale")!!
        assertArrayEquals(floatArrayOf(.2126f, .7152f, .0722f, 0f, 0f), gray.copyOfRange(0, 5), 0f)
        assertArrayEquals(gray.copyOfRange(0, 5), gray.copyOfRange(5, 10), 0f)
        assertArrayEquals(gray.copyOfRange(0, 5), gray.copyOfRange(10, 15), 0f)
        for (key in listOf("grayscale", "invert", "sepia")) {
            val matrix = readerColorMatrix(key)!!
            assertEquals(20, matrix.size); assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f, 0f), matrix.copyOfRange(15, 20), 0f)
        }
        assertEquals(-1f, readerColorMatrix("invert")!![0], 0f); assertEquals(255f, readerColorMatrix("invert")!![4], 0f)
        assertEquals(.393f, readerColorMatrix("sepia")!![0], 0f)
    }

    @Test fun wordSpacingPreservesEveryCharacterAndAbsoluteAnchor() {
        val text = "one  two\n\uD83D\uDE00\u00a0three"
        val styled = novelWordSpacing(text, 1.0, 3.0)
        assertEquals(text, styled.text)
        assertEquals(listOf("  ", "\u00a0"), styled.spanStyles.map { text.substring(it.start, it.end) })
        assertTrue(novelWordSpacing(text, 1.0, 0.0).spanStyles.isEmpty())
    }

    @Test fun largeFontBlocksStayBoundedWithoutChangingContentOrRevision() = runBlocking<Unit> {
        val text = ("a \uD83D\uDE00\n".repeat(2000))
        val original = novelDocument(text)
        val smaller = original.withBlockUnits(31)
        assertEquals(text, smaller.blocks.joinToString("") { it.text })
        assertEquals(original.revision, smaller.revision); assertEquals(original.length, smaller.length)
        assertTrue(smaller.blocks.all { it.text.length in 1..31 && Charsets.UTF_8.newEncoder().canEncode(it.text) })
        for (offset in text.indices step 11) {
            val block = smaller.blocks[smaller.blockAt(offset)!!]
            assertTrue(offset in block.start until block.start + block.text.length)
        }
    }
}

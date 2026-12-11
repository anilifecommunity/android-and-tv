package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class NovelDocumentTest {
    @Test fun hugeParagraphsAreBoundedWithoutLosingUnicodeOrWhitespace() {
        val text = "x".repeat(2047) + "\uD83D\uDE00" + " y\r\n" + "z".repeat(9000) + "\n\n"
        val document = novelDocument(text)
        assertEquals(text, document.blocks.joinToString("") { it.text })
        assertTrue(document.blocks.all { it.text.length in 1..2048 && Charsets.UTF_8.newEncoder().canEncode(it.text) })
        var position = 0
        document.blocks.forEach { assertEquals(position, it.start); position += it.text.length }
        assertEquals(text.length, position)
        assertEquals(document.revision, novelDocument(text).revision)
        assertNotEquals(document.revision, novelDocument(text + "changed").revision)
        assertEquals("NovelDocument", document.toString()); assertEquals("NovelTextBlock", document.blocks.first().toString())
    }

    @Test fun characterAnchorsFindTheirBlockAtEveryBoundary() {
        val document = novelDocument("x".repeat(10_000))
        assertEquals(0, document.blockAt(-100)); assertEquals(0, document.blockAt(2047))
        assertEquals(1, document.blockAt(2048)); assertEquals(document.blocks.lastIndex, document.blockAt(Int.MAX_VALUE))
        for (offset in 0 until document.length) {
            val block = document.blocks[document.blockAt(offset)!!]
            assertTrue(offset in block.start until block.start + block.text.length)
        }
    }

    @Test fun blankContentNeverCompletesAndLongContentUsesBoundedPermille() {
        val empty = novelDocument("")
        assertNull(empty.blockAt(0)); assertEquals(0, empty.permille(0, true))
        assertEquals(0, novelDocument(" \n\t").permille(3, true))
        val chapter = novelDocument("x".repeat(10000))
        assertEquals(0, chapter.permille(-1, false)); assertEquals(950, chapter.permille(9500, false))
        assertEquals(1000, chapter.permille(100, true)); assertEquals(1000, chapter.permille(Int.MAX_VALUE, false))
    }

    @Test fun malformedUnicodeAndUnboundedInputAreRejected() {
        for (text in listOf("\uD800", "x".repeat(4 * 1024 * 1024 + 1))) {
            try { novelDocument(text); fail("Invalid chapter accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun paragraphGapsUseRealBoundariesWithoutChangingTextOrAnchors() = runBlocking {
        val text = "first\n\nsecond\n\nthird"
        val document = novelDocument(text)
        assertEquals(listOf("first\n\n", "second\n\n", "third"), document.blocks.map { it.text })
        assertEquals(listOf(0, 7, 15), document.blocks.map { it.start })
        val narrow = document.withBlockUnits(2)
        assertEquals(text, narrow.blocks.joinToString("") { it.text })
        assertEquals(document.revision, narrow.revision)
        assertTrue(narrow.blocks.all { it.text.length in 1..2 })
        assertEquals(2, narrow.blocks.count { it.text.endsWith("\n\n") })
        assertEquals(text.substring(3, 18), document.sliceBlocks(3, 18).joinToString("") { it.text })
        assertEquals(3, document.sliceBlocks(3, 18).first().start)
        assertTrue(document.sliceBlocks(0, 0).isEmpty())
        assertFalse(document.sliceBlocks(0, 6).last().paragraphEnd)
        assertTrue(document.sliceBlocks(6, 7).single().paragraphEnd)
    }
}

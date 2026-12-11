package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test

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
}

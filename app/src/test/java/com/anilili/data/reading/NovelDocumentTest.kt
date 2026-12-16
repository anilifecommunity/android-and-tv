package com.anilili.data.reading

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class NovelDocumentTest {
    private fun image(index: Int, offset: Int) = NovelIllustration(offset, "image-sha256-" + index.toString(16).padStart(64, '0'), "Illustration $index")

    @Test fun mixedBlocksKeepExactTextStylesUnicodeAndOrderedDuplicateOffsets() = runBlocking {
        val text = "ab📚 cd\n\nend"
        val illustrations = listOf(image(1, 0), image(2, 4), image(3, 4), image(4, text.length))
        val styles = listOf(com.anilili.data.model.NovelInlineStyle(0, 4, bold = true))
        val document = novelDocument(text, styles, illustrations)
        assertEquals(text, document.blocks.joinToString("") { it.text })
        assertEquals(novelDocument(text, styles).revision, document.revision)
        assertEquals(illustrations, document.illustrations)
        assertSame(illustrations[0], document.blocks[document.blockAt(0)!!].illustration)
        assertSame(illustrations[1], document.blocks[document.blockAt(4)!!].illustration)
        assertNull(document.blocks[document.blockAt(0, preferText = true)!!].illustration)
        assertNull(document.blocks[document.blockAt(4, preferText = true)!!].illustration)
        assertEquals(4, document.blocks[document.blockAt(4, preferText = true)!!].start)
        val narrow = document.withBlockUnits(2)
        assertEquals(text, narrow.blocks.joinToString("") { it.text })
        assertEquals(illustrations, narrow.illustrations); assertEquals(styles, narrow.styles)
        assertTrue(narrow.blocks.all { it.text.length <= 2 && Charsets.UTF_8.newEncoder().canEncode(it.text) })
        assertEquals(illustrations.subList(1, 3), document.sliceBlocks(1, text.length).mapNotNull { it.illustration })
        assertEquals("NovelIllustration", illustrations.first().toString())
    }

    @Test fun mixedProgressIncludesPresentedImagesAndDoesNotCompleteImageOnlyContentOnOpen() {
        val images = listOf(image(1, 0), image(2, 2), image(3, 4))
        val document = novelDocument("abcd", illustrations = images)
        assertEquals(0, document.permille(0, false, images[0].pageId, 0.0))
        assertEquals(143, document.permille(0, false, images[0].pageId, 1.0))
        assertEquals(500, document.permille(2, false, images[1].pageId, 0.5))
        assertEquals(857, document.permille(4, false, images[2].pageId, 0.0))
        assertEquals(1000, document.permille(4, false, images[2].pageId, 1.0))
        val only = novelDocument("", illustrations = listOf(image(1, 0), image(2, 0)))
        assertTrue(only.hasContent); assertEquals(0, only.permille(0, false))
        assertEquals(250, only.permille(0, false, images[0].pageId, 0.5))
        assertEquals(500, only.permille(0, false, images[0].pageId, 1.0))
        assertEquals(1000, only.permille(0, false, images[1].pageId, 1.0))
        assertEquals(imageReadingAnchor(images[0].pageId!!, 0.5), only.imageAnchorAt(250))
        assertEquals(imageReadingAnchor(images[1].pageId!!, 0.0), only.imageAnchorAt(500))
        assertEquals(imageReadingAnchor(images[1].pageId!!, 0.5), only.imageAnchorAt(750))
        assertEquals(imageReadingAnchor(images[1].pageId!!, 1.0), only.imageAnchorAt(1000))
        assertNull(document.imageAnchorAt(500))
    }

    @Test fun invalidPlacementsCannotSplitUnicodeReuseAnIdentityOrExceedBounds() {
        for (placements in listOf(listOf(image(1, 3)), listOf(image(1, 5)), listOf(image(1, 2), image(2, 0)),
            listOf(image(1, 0), image(1, 4)), List(2001) { NovelIllustration(0, null, "") })) {
            try { novelDocument("ab📚", illustrations = placements); fail("Invalid placement accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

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

package com.anilili.data.reading

import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NovelPaginationTest {
    private fun image(index: Int, offset: Int) = NovelIllustration(offset, "image-sha256-" + index.toString(16).padStart(64, '0'), "")
    private fun slices(text: String, pages: NovelPagination) = (0 until pages.size).map { text.substring(pages.start(it), pages.end(it)) }

    @Test fun mixedBookPagesKeepSourceOrderAndDistinguishCoverTextAndImageResumes() = runBlocking {
        val text = "abcdef"
        val images = listOf(image(1, 0), image(2, 3), image(3, 3), image(4, 6))
        val document = novelDocument(text, illustrations = images)
        val pages = paginateNovelDocument(document) { start, end -> end - start <= 2 }
        assertEquals(listOf("", "ab", "c", "", "", "de", "f", ""), slices(text, pages))
        assertEquals(text, slices(text, pages).joinToString(""))
        assertEquals(images, pages.illustrations.values.toList())
        assertEquals(listOf(0, 3, 4, 7), pages.illustrations.keys.toList())
        assertEquals(0, pages.restoredPage(0, null, false))
        assertEquals(1, pages.restoredPage(0, null, true))
        assertEquals(5, pages.restoredPage(3, null, true))
        assertEquals(4, pages.restoredPage(3, imageReadingAnchor(images[2].pageId!!, 0.5), true))
        for (offset in text.indices) {
            val page = pages.pageAt(offset)
            assertNull(pages.illustrations[page])
            assertTrue(offset in pages.start(page) until pages.end(page))
        }
    }

    @Test fun imageOnlyAndUnicodeChaptersDoNotCreateEmptyTextPagesOrSplitCharacters() = runBlocking {
        val images = listOf(image(1, 0), image(2, 0))
        val only = paginateNovelDocument(novelDocument("", illustrations = images)) { _, _ -> error("Image measured as text") }
        assertEquals(2, only.size); assertEquals(images, only.illustrations.values.toList())
        assertEquals(1, only.restoredPage(0, imageReadingAnchor(images[1].pageId!!, 0.7), true))
        val text = "a📚bc"
        val pages = paginateNovelDocument(novelDocument(text, illustrations = listOf(image(1, 1), image(2, 3)))) { start, end -> end - start <= 2 }
        assertEquals(text, slices(text, pages).joinToString(""))
        assertTrue(slices(text, pages).all { Charsets.UTF_8.newEncoder().canEncode(it) })
    }

    @Test fun mixedIndexesKeepTheGlobalBoundAndCancelDuringTextMeasurement() = runBlocking {
        try {
            paginateNovelDocument(novelDocument("x".repeat(131_072), illustrations = listOf(image(1, 0)))) { start, end -> end - start == 1 }
            fail("Combined image and text index exceeded its bound")
        } catch (_: IllegalStateException) { }
        var calls = 0
        val job = launch {
            paginateNovelDocument(novelDocument("text", illustrations = listOf(image(1, 0)))) { _, _ ->
                calls++; currentCoroutineContext().cancel(); true
            }
        }
        job.join(); assertTrue(job.isCancelled); assertEquals(1, calls)
    }

    @Test fun longChaptersAreContiguousWordBoundedPagesWithoutDroppedCharacters() = runBlocking {
        val text = (0..199).joinToString(" ") { "Sentence $it has quite a few words." }
        val pages = paginateNovelText(text) { start, end -> end - start <= 80 }
        val pieces = slices(text, pages)
        assertTrue(pages.size > 1)
        assertEquals(text, pieces.joinToString(""))
        assertTrue(pieces.all { it.length <= 80 })
        assertTrue(pieces.dropLast(1).all { it.last().isWhitespace() })
        for (offset in text.indices) {
            val page = pages.pageAt(offset)
            assertTrue(offset in pages.start(page) until pages.end(page))
        }
        assertEquals(0, pages.pageAt(-99)); assertEquals(pages.size - 1, pages.pageAt(Int.MAX_VALUE))
    }

    @Test fun shortAndEmptyChaptersHaveOnePage() = runBlocking {
        for (text in listOf("", "Just a short line.")) {
            val pages = paginateNovelText(text) { _, _ -> true }
            assertEquals(1, pages.size)
            assertEquals(listOf(text), slices(text, pages))
            assertEquals(0, pages.pageAt(0))
        }
    }

    @Test fun whitespaceAndUnicodePairsSurviveNarrowPageBoundaries() = runBlocking {
        val text = "\tOne\uD83D\uDE00 two \n three   ".repeat(50)
        val pages = paginateNovelText(text) { start, end -> end - start <= 9 }
        val pieces = slices(text, pages)
        assertEquals(text, pieces.joinToString(""))
        assertTrue(pieces.all { it.length <= 9 && Charsets.UTF_8.newEncoder().canEncode(it) })
        val faces = "\uD83D\uDE00".repeat(40)
        val oneFace = paginateNovelText(faces) { start, end -> end - start <= 2 }
        assertEquals(List(40) { "\uD83D\uDE00" }, slices(faces, oneFace))
    }

    @Test fun inheritedStyleRangesSurviveTheSamePageSlices() = runBlocking {
        val source = buildAnnotatedString {
            append("plain lead in text ")
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("BOLDWORD") }
            append(" and plain trailing text.")
        }
        val pages = paginateNovelText(source.text) { start, end -> end - start <= 20 }
        val rebuilt = buildAnnotatedString {
            for (page in 0 until pages.size) append(source.subSequence(pages.start(page), pages.end(page)))
        }
        assertEquals(source.text, rebuilt.text)
        val bold = rebuilt.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals("BOLDWORD", rebuilt.text.substring(bold.start, bold.end))
    }

    @Test fun probesAreBoundedAndDoNotLayOutTheEntireTailForEveryPage() = runBlocking {
        val text = "x".repeat(200_000)
        var calls = 0
        var maximum = 0
        val pages = paginateNovelText(text) { start, end ->
            calls++; maximum = maxOf(maximum, end - start); end - start <= 1000
        }
        assertEquals(text, slices(text, pages).joinToString(""))
        assertTrue(maximum <= 1024)
        assertTrue(calls < pages.size * 24)
        var boundedMaximum = 0
        val bounded = paginateNovelText(text) { start, end -> boundedMaximum = maxOf(boundedMaximum, end - start); true }
        assertEquals(4, bounded.size)
        assertTrue(boundedMaximum <= 65_536)
        assertEquals(text, slices(text, bounded).joinToString(""))
    }

    @Test fun impossibleRoomAndAnExcessiveIndexFailWithoutReturningPartialContent() = runBlocking {
        try { paginateNovelText("a") { _, _ -> false }; fail("Unreadable page accepted") } catch (_: IllegalStateException) { }
        try { paginateNovelText("x".repeat(131_073)) { start, end -> end - start == 1 }; fail("Unbounded page index accepted") }
        catch (_: IllegalStateException) { }
        try { paginateNovelText("\uD800") { _, _ -> true }; fail("Malformed text accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun aRetiredLayoutStopsBeforeFurtherMeasurements() = runBlocking {
        var calls = 0
        val job = launch {
            paginateNovelText("a".repeat(1000)) { _, _ -> calls++; currentCoroutineContext().cancel(); true }
        }
        job.join()
        assertTrue(job.isCancelled); assertEquals(1, calls)
    }
}

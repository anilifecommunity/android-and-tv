package com.anilili.data.extensions

import com.anilili.data.reading.novelDocument
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceNovelIllustrationsTest {
    private suspend fun chapter(html: String, locator: String? = "https://books.example/series/chapter.html") =
        decodeSourceChapterText(buildJsonObject { put("html", html) }, locator)

    @Test fun nativeDocumentMapsOnlyValidatedImagesToDistinctOpaqueOccurrenceIds() = runBlocking<Unit> {
        val source = chapter("<img src='same.png'><b>Safe📚</b><img src='file:///private'><img src='same.png'>")
        val document = novelDocument(source)
        val ids = com.anilili.data.reading.sourcePageIds(source.illustrations.mapNotNull { it.image })
        assertEquals(2, ids.distinct().size)
        assertEquals(listOf(ids[0], null, ids[1]), document.illustrations.map { it.pageId })
        assertEquals(source.illustrations.map { it.offset }, document.illustrations.map { it.offset })
        assertEquals(source.text, document.blocks.joinToString("") { it.text })
        assertEquals(source.styles, document.styles)
        assertEquals(novelDocument(source.text).revision, document.revision)
        assertTrue(document.illustrations.all { !it.toString().contains("private") && !it.toString().contains("same.png") })
    }

    @Test fun orderedPlacementsPreserveTextStylesAndExistingUtf16Revision() = runBlocking<Unit> {
        val html = "<img src='cover.png'><p><b>A📚</b><img src='../illustration.png' alt='One &amp; two'> end</p><img src='cover.png'>"
        val result = chapter(html)
        val before = SourceHtmlText.extract(html.toByteArray(), true).toString(Charsets.UTF_8)
        assertEquals(before, result.text)
        assertEquals(novelDocument(before).revision, novelDocument(result.text, result.styles).revision)
        assertEquals(listOf(0, 3, result.text.length), result.illustrations.map { it.offset })
        assertEquals(listOf("https://books.example/series/cover.png", "https://books.example/illustration.png", "https://books.example/series/cover.png"),
            result.illustrations.map { it.image?.url })
        assertEquals("One & two", result.illustrations[1].alt)
        assertTrue(result.styles.single().bold)
        assertEquals(3, result.styles.single().end)
        assertEquals(2, result.illustrations.mapNotNull { it.image }.count { it.url.endsWith("cover.png") })
    }

    @Test fun unsafeAndUnresolvableResourcesRemainRedactedPlaceholders() = runBlocking<Unit> {
        val unsafe = listOf("file:///private/key", "content://media/image", "data:image/png;base64,a", "javascript:secret()",
            "https://user:secret@images.example/a", "https://127.0.0.1/a", "https://localhost/a", "http://images.example/a",
            "https://images.example:444/a", "https://images.example/a#fragment", "https://images.example/a\\b", "bad path.png", "")
        val result = chapter(unsafe.joinToString("") { "<img src='$it' alt='unsupported'>" })
        assertEquals(unsafe.size, result.illustrations.size)
        assertTrue(result.illustrations.all { it.image == null })
        assertTrue(result.illustrations.all { it.toString() == "SourceNovelIllustration" })
        assertNull(chapter("<img src='relative.png'>", "opaque-chapter-id").illustrations.single().image)
        assertEquals("https://images.example/a", chapter("<img src='https://images.example/a'>", "opaque-chapter-id").illustrations.single().image!!.url)
    }

    @Test fun explicitTextEncodedMarkupAndInertElementsCannotGrantResources() = runBlocking<Unit> {
        val literal = "<img src='https://images.example/a'>"
        val explicit = decodeSourceChapterText(buildJsonObject { put("text", literal); put("html", literal); put("folder", "/private") })
        assertEquals(literal, explicit.text); assertTrue(explicit.illustrations.isEmpty())
        assertTrue(chapter("&lt;img src='https://images.example/a'&gt;").illustrations.isEmpty())
        val inert = chapter("<script>document.write(\"<img src='https://images.example/a'>\")</script><style>body{background:url(https://images.example/b)}</style><template><img src='c.png'></template><iframe src='https://images.example/d'></iframe><img src='real.png'>")
        assertEquals(listOf("https://books.example/series/real.png"), inert.illustrations.map { it.image?.url })
        assertEquals("https://books.example/series/real.png", chapter("<base href='https://wrong.example/'><img src='real.png'>").illustrations.single().image!!.url)
    }

    @Test fun imageOnlyChaptersDuplicatesProtocolRelativePathsAndEmptyAltAreRetained() = runBlocking<Unit> {
        val result = chapter("<img src='//images.example/a'><img src='//images.example/a'>")
        assertEquals("", result.text)
        assertEquals(listOf(0, 0), result.illustrations.map { it.offset })
        assertTrue(result.illustrations.all { it.alt.isEmpty() && it.image?.headers?.size == 0 })
        assertEquals(listOf("https://images.example/a", "https://images.example/a"), result.illustrations.map { it.image?.url })
    }

    @Test fun resourceCountsLocatorsAndAltTextStayBoundedWithoutSplittingUnicode() = runBlocking<Unit> {
        val result = chapter("<img src='${"x".repeat(8193)}' alt='${"📚".repeat(600)}'>")
        assertNull(result.illustrations.single().image)
        assertEquals("📚".repeat(512), result.illustrations.single().alt)
        assertEquals(2000, chapter("<img src='a.png'>".repeat(2000)).illustrations.size)
        try { chapter("<img src='a.png'>".repeat(2001)); fail("Image limit accepted") }
        catch (_: InvalidSourceReadingResult) { }
    }
}

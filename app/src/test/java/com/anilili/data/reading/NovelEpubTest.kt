package com.anilili.data.reading

import android.app.Application
import com.anilili.data.model.NovelInlineStyle
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NovelEpubTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun xml(zip: ZipFile, path: String) = zip.getInputStream(zip.getEntry(path)).use {
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(it)
    }

    @Test fun storedMimetypeStrictXmlSpineAndBothTablesOfContentsKeepSelectedOrder() = runBlocking<Unit> {
        val output = File(temporary.root, "book.epub")
        val chapters = listOf(EpubChapter("Second & <part>", "2.5"), EpubChapter("Chapter 3 [IMG]", "3"))
        val text = "  中文 📚\n\n<script>literal & text</script>\u0000\u0001 tail  "
        val loaded = mutableListOf<Int>()
        NovelEpub.write(output, "Book & <title>", chapters, true, {}, { loaded.add(it); EpubText(text) })
        assertEquals(listOf(0, 1), loaded)
        ZipInputStream(output.inputStream()).use { zip ->
            val first = zip.nextEntry
            assertEquals("mimetype", first.name); assertEquals(java.util.zip.ZipEntry.STORED, first.method)
            assertEquals("application/epub+zip", zip.readBytes().toString(Charsets.US_ASCII))
        }
        ZipFile(output).use { zip ->
            val entries = zip.entries().asSequence().toList()
            entries.filter { it.name != "mimetype" }.forEach { xml(zip, it.name) }
            val container = xml(zip, "META-INF/container.xml")
            assertEquals("OEBPS/content.opf", container.getElementsByTagNameNS("*", "rootfile").item(0).attributes.getNamedItem("full-path").nodeValue)
            val packageFile = xml(zip, "OEBPS/content.opf")
            val refs = packageFile.getElementsByTagNameNS("*", "itemref")
            assertEquals(listOf("ch1", "ch2"), (0 until refs.length).map { refs.item(it).attributes.getNamedItem("idref").nodeValue })
            assertEquals("und", packageFile.getElementsByTagNameNS("*", "language").item(0).textContent)
            val expected = listOf("Chapter 2.5: Second & <part>", "Chapter 3 [IMG]")
            val links = xml(zip, "OEBPS/nav.xhtml").getElementsByTagNameNS("*", "a")
            assertEquals(expected, (0 until links.length).map { links.item(it).textContent })
            val labels = xml(zip, "OEBPS/toc.ncx").getElementsByTagNameNS("*", "navLabel")
            assertEquals(expected, (0 until labels.length).map { labels.item(it).textContent })
            val chapter = xml(zip, "OEBPS/ch001.xhtml")
            assertEquals(text.replace("\u0000", "").replace("\u0001", ""), chapter.getElementsByTagNameNS("*", "pre").item(0).textContent)
            assertEquals(0, chapter.getElementsByTagNameNS("*", "script").length)
            assertNull(zip.getEntry("OEBPS/ch003.xhtml"))
        }
        assertEquals(listOf("book.epub"), temporary.root.listFiles()!!.map { it.name })
    }

    @Test fun chapterNumbersAvoidDuplicatePrefixesAndPreserveFractionsAndTitleOnlyMode() {
        listOf("Chapter 1 [IMG]", "Ch.1", "Episode 1", "#1", "1. First").forEach {
            assertEquals(it, epubChapterTitle(EpubChapter(it, "1.0"), true))
        }
        assertEquals("Chapter 1: 10 reasons", epubChapterTitle(EpubChapter("10 reasons", "1"), true))
        assertEquals("Chapter 1.5: Next", epubChapterTitle(EpubChapter("Next", "1.500"), true))
        assertEquals("Next", epubChapterTitle(EpubChapter("Next", "1.5"), false))
        assertEquals("Next", epubChapterTitle(EpubChapter("Next"), true))
        assertEquals("Next", epubChapterTitle(EpubChapter("Next", "1e999999"), true))
    }

    @Test fun typedFormattingExportsOnlySafeInlineTagsAndKeepsLiteralText() = runBlocking<Unit> {
        val output = File(temporary.root, "styled.epub")
        val text = "Plain bold italic <not markup>"
        val start = text.indexOf("bold"); val end = text.indexOf(" <")
        NovelEpub.write(output, "Book", listOf(EpubChapter("One")), false, {}, {
            EpubText(text, listOf(NovelInlineStyle(start, end, bold = true, italic = true)))
        })
        ZipFile(output).use { zip ->
            val chapter = xml(zip, "OEBPS/ch001.xhtml")
            assertEquals(text, chapter.getElementsByTagNameNS("*", "pre").item(0).textContent)
            assertEquals("bold italic", chapter.getElementsByTagNameNS("*", "strong").item(0).textContent)
            assertEquals("bold italic", chapter.getElementsByTagNameNS("*", "em").item(0).textContent)
            assertEquals(0, chapter.getElementsByTagNameNS("*", "not").length)
        }
    }

    @Test fun failureCancellationAndExistingExportsKeepGoodFilesAndRemoveOnlyOwnPartials() = runBlocking<Unit> {
        val output = File(temporary.root, "book.epub")
        val good = File(temporary.root, "other.epub").apply { writeText("keep") }
        suspend fun rejected(load: suspend (Int) -> String) {
            try { NovelEpub.write(output, "Book", listOf(EpubChapter("One")), false, {}, { EpubText(load(it)) }); fail("Invalid export accepted") }
            catch (_: IllegalArgumentException) { }
            catch (_: CancellationException) { }
            assertFalse(output.exists()); assertEquals("keep", good.readText())
            assertEquals(listOf("other.epub"), temporary.root.listFiles()!!.map { it.name })
        }
        rejected { "" }; rejected { "a".repeat(MAX_CHAPTER_TEXT_BYTES + 1) }; rejected { throw CancellationException("fixture") }
        output.writeText("existing")
        try { NovelEpub.write(output, "Book", listOf(EpubChapter("One")), false, {}, { EpubText("new") }); fail("Good export replaced") }
        catch (_: IllegalStateException) { }
        assertEquals("existing", output.readText())
    }

    @Test fun filenamesStayWithinUtf8LimitsWithoutSplittingEmojiOrAllowingPaths() {
        val name = epubFileStem("📚".repeat(80))
        assertEquals(120, name.toByteArray(Charsets.UTF_8).size)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(name))
        assertEquals("Novel", epubFileStem(" .. "))
        assertFalse(epubFileStem("../Book\\name:?.").contains('/'))
        assertEquals("𐀺", epubFileStem("𐀺"))
    }
}

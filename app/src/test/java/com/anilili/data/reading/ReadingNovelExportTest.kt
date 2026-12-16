package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceImageRepository
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import java.io.File
import java.util.zip.ZipFile
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.shadows.ShadowBitmapFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingNovelExportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val account = AccountScope("profile", null)
    private lateinit var files: ReadingChapterFiles
    private lateinit var images: SourceImageRepository
    private lateinit var destination: File
    private lateinit var previous: DownloadLocation
    private var current = account
    private val root get() = File(context.filesDir, "reading-chapters")
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
    private suspend fun saved(index: Int, styled: Boolean = false, illustrated: Boolean = false, body: String = "Owned text $index"): ReadingDownload {
        val source = MediaSourceRef("quickjs", "repository", "source", "novel", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source)
        val record = ReadingDownload(index.toString(16).padStart(64, '0'), ref, "chapter-$index", "f".repeat(64), "Book 📚", "Part $index",
            ReadingDownloadStatus.DOWNLOADING, index.toString(16).padStart(32, '0'), index.toLong(), sourceOrdinal = "$index", groupId = "e".repeat(64))
        val styles = if (styled) listOf(NovelInlineStyle(6, body.length, bold = true)) else emptyList()
        val placements = if (!illustrated) emptyList() else listOf(
            NovelIllustration(0, "image-sha256-" + (index * 10).toString(16).padStart(64, '0'), ""),
            NovelIllustration(minOf(8, body.length), "image-sha256-" + (index * 10 + 1).toString(16).padStart(64, '0'), "<img onerror='literal()'> & caption"))
        val pages = placements.mapIndexed { page, placement ->
            images.stage(validate = {}) { it.write(png) }.use { files.savePage(account, record, page, placement.pageId!!, it) }
        }
        return files.publish(account, record, pages, files.saveText(account, record, body, styles, placements))
    }
    @Before fun start() {
        root.deleteRecursively()
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        images = SourceImageRepository(context, true, {}, broker = { error("Export must not use HTTP") })
        files = ReadingChapterFiles(context, images) { check(it == current) }
        previous = DownloadLocations.current(context); destination = temporary.newFolder("destination")
        ShadowStatFs.registerStats(destination.absolutePath, 1_000_000, 1_000_000, 1_000_000)
        DownloadLocations.setLocation(context, DownloadLocation.AppDirectory(destination.path))
    }
    @After fun stop() { DownloadLocations.setLocation(context, previous); root.deleteRecursively() }

    @Test fun illustratedAndImageOnlyChaptersExportRealStoredResourcesAndReleaseEveryArchive() = runBlocking<Unit> {
        val chapters = listOf(saved(1, styled = true, illustrated = true), saved(2, illustrated = true, body = ""))
        val exporter = ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }
        val published = exporter.save(account, chapters, true) { _, _ -> }
        ZipFile(File(published.uri.path!!)).use { zip ->
            val resources = zip.entries().asSequence().filter { it.name.startsWith("OEBPS/images/") }.toList()
            assertEquals(4, resources.size)
            resources.forEach {
                assertEquals(java.util.zip.ZipEntry.STORED, it.method)
                assertTrue(it.name.endsWith(".png"))
                assertArrayEquals(png, zip.getInputStream(it).use { input -> input.readBytes() })
            }
            fun xml(path: String) = zip.getInputStream(zip.getEntry(path)).use { input ->
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true; setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }.newDocumentBuilder().parse(input)
            }
            val items = xml("OEBPS/content.opf").getElementsByTagNameNS("*", "item")
            val imageItems = (0 until items.length).map { items.item(it) }.filter { it.attributes.getNamedItem("id").nodeValue.startsWith("img") }
            assertEquals(4, imageItems.size)
            imageItems.forEach { assertEquals("image/png", it.attributes.getNamedItem("media-type").nodeValue) }
            val chapter = xml("OEBPS/ch001.xhtml")
            assertEquals("Owned text 1", chapter.getElementsByTagNameNS("*", "pre").item(0).textContent)
            val bold = chapter.getElementsByTagNameNS("*", "strong")
            assertEquals("text 1", (0 until bold.length).joinToString("") { bold.item(it).textContent })
            val illustrations = chapter.getElementsByTagNameNS("*", "img")
            assertEquals(2, illustrations.length)
            assertEquals("Illustration", illustrations.item(0).attributes.getNamedItem("alt").nodeValue)
            assertEquals("<img onerror='literal()'> & caption", illustrations.item(1).attributes.getNamedItem("alt").nodeValue)
            assertEquals(0, chapter.getElementsByTagNameNS("*", "script").length)
            assertEquals(2, xml("OEBPS/ch002.xhtml").getElementsByTagNameNS("*", "img").length)
        }
        withTimeout(5000) {
            val first = files.open(account, chapters[0])
            try { files.open(account, chapters[1]).use { assertEquals("", it.text()) } }
            finally { first.closeAndJoin() }
        }
        assertTrue(File(context.cacheDir, "source-page-staging").listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellingBetweenIllustratedChaptersPreservesTheGoodBookAndOriginalDownloads() = runBlocking<Unit> {
        val chapters = listOf(saved(1, illustrated = true), saved(2, illustrated = true))
        val exporter = ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }
        val good = exporter.save(account, chapters.take(1), false) { _, _ -> }
        try {
            exporter.save(account, chapters, false) { done, _ -> if (done == 1) throw CancellationException("fixture") }
            fail("Cancelled illustrated export was published")
        } catch (_: CancellationException) { }
        assertEquals(listOf(File(good.uri.path!!).canonicalFile), destination.walkTopDown().filter { it.isFile }.map { it.canonicalFile }.toList())
        chapters.forEach { files.open(account, it).use { session -> assertTrue(session.text().startsWith("Owned text")) } }
        assertTrue(File(context.cacheDir, "source-page-staging").listFiles().orEmpty().isEmpty())
        assertFalse(DownloadLocations.scratchDirectory(context, DownloadLocations.current(context)).listFiles().orEmpty().any { it.name.startsWith("reading-") })
    }

    @Test fun verifiedSelectedChaptersPublishToTheChosenLocationWithoutReplacingExistingBooks() = runBlocking<Unit> {
        val chapters = listOf(saved(2), saved(3))
        val exporter = ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }
        val progress = mutableListOf<Int>()
        val first = exporter.save(account, chapters, true) { done, total -> assertEquals(2, total); progress.add(done) }
        val second = exporter.save(account, chapters.take(1), false) { _, _ -> }
        assertEquals(listOf(1, 2), progress)
        assertNotEquals(first.uri, second.uri)
        val firstFile = File(first.uri.path!!)
        assertTrue(firstFile.canonicalPath.startsWith(destination.canonicalPath + File.separator))
        ZipFile(firstFile).use { zip ->
            val content = zip.getInputStream(zip.getEntry("OEBPS/ch001.xhtml")).reader().readText()
            assertTrue(content.contains("Owned text 2")); assertFalse(content.contains("Owned text 1"))
        }
        chapters.forEach { files.open(account, it).use { session -> assertTrue(session.text().startsWith("Owned text")) } }
    }

    @Test fun cancellationAndRetirementAfterPublicationRemoveOnlyTheNewExport() = runBlocking<Unit> {
        val chapter = saved(1)
        val good = ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }.save(account, listOf(chapter), true) { _, _ -> }
        val exporter = ReadingNovelExport(context, files) { owner, _ ->
            if (destination.walkTopDown().count { it.isFile && it.extension == "epub" } > 1) current = AccountScope("new-profile", null)
            check(owner == current)
        }
        try { exporter.save(account, listOf(chapter), true) { _, _ -> }; fail("Retired export accepted") }
        catch (_: IllegalStateException) { }
        assertEquals(listOf(File(good.uri.path!!).canonicalFile), destination.walkTopDown().filter { it.isFile }.map { it.canonicalFile }.toList())
        current = account
        try { exporter.save(account, listOf(chapter), true) { _, _ -> throw CancellationException("fixture") }; fail("Cancelled export accepted") }
        catch (_: CancellationException) { }
        assertEquals(1, destination.walkTopDown().count { it.isFile })
        files.open(account, chapter).use { assertEquals("Owned text 1", it.text()) }
        val scratch = DownloadLocations.scratchDirectory(context, DownloadLocations.current(context))
        assertFalse(scratch.listFiles().orEmpty().any { it.name.startsWith("reading-") })
    }

    @Test fun aFullDestinationRejectsPublicationAndKeepsTheOwnedDownload() = runBlocking<Unit> {
        val chapter = saved(1)
        ShadowStatFs.registerStats(destination.absolutePath, 0, 0, 0)
        try { ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }.save(account, listOf(chapter), false) { _, _ -> }; fail("Full destination accepted") }
        catch (_: IllegalStateException) { }
        assertFalse(destination.walkTopDown().any { it.isFile })
        files.open(account, chapter).use { assertEquals("Owned text 1", it.text()) }
    }

    @Test fun ownedFormattingReachesExportWithoutFetchingOrReinterpretingTheChapter() = runBlocking<Unit> {
        val chapter = saved(1, styled = true)
        val saved = ReadingNovelExport(context, files) { owner, _ -> check(owner == current) }.save(account, listOf(chapter), false) { _, _ -> }
        ZipFile(File(saved.uri.path!!)).use { zip ->
            val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
                .parse(zip.getInputStream(zip.getEntry("OEBPS/ch001.xhtml")))
            assertEquals("Owned text 1", document.getElementsByTagNameNS("*", "pre").item(0).textContent)
            assertEquals("text 1", document.getElementsByTagNameNS("*", "strong").item(0).textContent)
        }
    }
}

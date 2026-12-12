package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceImageRepository
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import com.anilili.playback.*
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingNovelExportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val account = AccountScope("profile", null)
    private lateinit var files: ReadingChapterFiles
    private lateinit var destination: File
    private lateinit var previous: DownloadLocation
    private var current = account
    private val root get() = File(context.filesDir, "reading-chapters")
    private suspend fun saved(index: Int, styled: Boolean = false): ReadingDownload {
        val source = MediaSourceRef("quickjs", "repository", "source", "novel", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source)
        val record = ReadingDownload(index.toString(16).padStart(64, '0'), ref, "chapter-$index", "f".repeat(64), "Book 📚", "Part $index",
            ReadingDownloadStatus.DOWNLOADING, index.toString(16).padStart(32, '0'), index.toLong(), sourceOrdinal = "$index", groupId = "e".repeat(64))
        val body = "Owned text $index"
        val styles = if (styled) listOf(NovelInlineStyle(6, body.length, bold = true)) else emptyList()
        return files.publish(account, record, emptyList(), files.saveText(account, record, body, styles))
    }
    @Before fun start() {
        root.deleteRecursively()
        files = ReadingChapterFiles(context, SourceImageRepository(context, true, {}, broker = { error("Export must not use HTTP") })) { check(it == current) }
        previous = DownloadLocations.current(context); destination = temporary.newFolder("destination")
        ShadowStatFs.registerStats(destination.absolutePath, 1_000_000, 1_000_000, 1_000_000)
        DownloadLocations.setLocation(context, DownloadLocation.AppDirectory(destination.path))
    }
    @After fun stop() { DownloadLocations.setLocation(context, previous); root.deleteRecursively() }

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

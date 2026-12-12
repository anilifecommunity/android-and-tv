package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.*
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingChapterFilesTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val root get() = File(context.filesDir, "reading-chapters")
    private val staging get() = File(context.cacheDir, "source-page-staging")
    private val account = AccountScope("profile", null)
    private lateinit var images: SourceImageRepository
    private lateinit var files: ReadingChapterFiles
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
    private val record: ReadingDownload get() {
        val source = MediaSourceRef("quickjs", "repository", "source", "title", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
        return ReadingDownload("a".repeat(64), ref, "chapter-1", "b".repeat(64), "Series", "Chapter 1.5",
            ReadingDownloadStatus.DOWNLOADING, "c".repeat(32), 1)
    }
    private fun pageId(index: Int) = "image-sha256-" + index.toString(16).padStart(64, '0')
    private fun owned(name: String): File = root.walkTopDown().single { it.isFile && it.name == name }
    private suspend fun save(index: Int, bytes: ByteArray = png, target: ReadingDownload = record): ReadingChapterPage =
        images.stage(validate = {}) { it.write(bytes) }.use { files.savePage(account, target, index, pageId(index), it) }
    private fun novel(): ReadingDownload {
        val source = requireNotNull(record.ref.sourceRef)
        return record.copy(ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source))
    }
    private suspend fun unavailable(block: suspend () -> Unit) {
        try { block(); fail("Invalid chapter accepted") } catch (failure: IOException) {
            assertFalse(failure.message.orEmpty().contains(root.path))
        }
    }

    @Before fun start() {
        root.deleteRecursively(); staging.deleteRecursively()
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        images = SourceImageRepository(context, true, {})
        files = ReadingChapterFiles(context, images) { check(it == account) }
    }
    @After fun stop() { root.deleteRecursively(); staging.deleteRecursively() }

    @Test fun severalOwnedSourcesLeaveBothArchiveSlotsFreeAndReadThroughBoundedTransientSessions() = runBlocking<Unit> {
        val records = (1..3).map { index ->
            val target = record.copy(id = index.toString(16).padStart(64, '0'), folderId = index.toString(16).padStart(32, '0'), unitId = "chapter-$index")
            files.publish(account, target, listOf(save(0, target = target)))
        }
        val sources = mutableListOf<ReadingChapterSource>()
        try {
            withTimeout(5000) { for (done in records) sources += files.source(account, done) }
            withTimeout(5000) {
                files.open(account, records[0]).use { files.open(account, records[1]).use { } }
                sources[0].page(0).use { sources[1].page(0).use {
                    files.open(account, records[0]).use { files.open(account, records[1]).use { } }
                } }
                sources.map { source -> async { source.page(0).use { assertArrayEquals(png, it.file.readBytes()) } } }.awaitAll()
            }
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        } finally { sources.forEach { it.closeAndJoin() } }
        records.forEach { assertTrue(files.available(account, it)) }
    }

    @Test fun authenticatedDimensionsDefaultToAbsentForLegacyManifestsWithoutRewritingThem() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        val metadata = owned("manifest.json")
        val value = storageJson.parseToJsonElement(metadata.readText()).jsonObject
        assertEquals(1, value.getValue("pages").jsonArray[0].jsonObject.getValue("width").jsonPrimitive.int)
        val legacy = JsonObject(value + ("pages" to JsonArray(value.getValue("pages").jsonArray.map { page ->
            JsonObject(page.jsonObject - "width" - "height")
        }))).toString().toByteArray(Charsets.UTF_8)
        metadata.writeBytes(legacy)
        val old = done.copy(artifactSha256 = extensionSha256(legacy))
        files.source(account, old).use { source ->
            assertNull(source.manifest.pages.single().width)
            assertNull(source.manifest.pages.single().height)
            source.page(0).use { assertEquals(1, it.width); assertEquals(1, it.height) }
        }
        assertArrayEquals(legacy, metadata.readBytes())
    }

    @Test fun sourcePageReadsStillAuthenticateChangedBytesEvenWhenFileSizeAndTimestampMatch() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        val archive = owned("chapter.cbz")
        val bytes = archive.readBytes(); val modified = archive.lastModified()
        files.source(account, done).use { source ->
            val offset = (0..bytes.size - png.size).first { start -> png.indices.all { bytes[start + it] == png[it] } }
            val changed = bytes.copyOf().also { it[offset + png.size - 1] = (it[offset + png.size - 1].toInt() xor 1).toByte() }
            archive.writeBytes(changed); assertTrue(archive.setLastModified(modified))
            source.validate()
            unavailable { source.page(0).close() }
            archive.writeBytes(bytes); assertTrue(archive.setLastModified(modified))
            source.page(0).use { assertArrayEquals(png, it.file.readBytes()) }
            val metadata = owned("manifest.json")
            metadata.appendText(" ")
            unavailable { source.page(0).close() }
        }
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun sourceRetirementAndCurrentRecordChecksDoNotDeleteTheSavedArtifact() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        var current = true
        val source = files.source(account, done) { check(current) }
        current = false
        unavailable { source.page(0).close() }
        current = true
        source.page(0).use { assertArrayEquals(png, it.file.readBytes()) }
        source.closeAndJoin()
        unavailable { source.page(0).close() }
        assertTrue(files.available(account, done)); assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun deletingAChapterCancelsAndJoinsItsPendingSourceReadBeforeRemovingOwnedFiles() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        var intercept = false
        val source = files.source(account, done) { if (intercept) { entered.complete(Unit); gate.await() } }
        intercept = true
        val reading = async { source.page(0).close() }
        try {
            withTimeout(5000) { entered.await(); files.remove(account, done); reading.join() }
            assertTrue(reading.isCancelled)
            assertFalse(files.available(account, done))
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        } finally { gate.complete(Unit); source.closeAndJoin(); reading.cancelAndJoin() }
    }

    @Test fun illustratedNovelsKeepExactTextStylesAndOwnedImagesAfterCleanup() = runBlocking<Unit> {
        val record = novel()
        val body = "ab📚 cd"
        val styles = listOf(NovelInlineStyle(0, 4, bold = true))
        val placements = listOf(NovelIllustration(0, pageId(0), "Cover"), NovelIllustration(4, null, "Unavailable"),
            NovelIllustration(4, pageId(1), "Two & <literal>"))
        val pages = listOf(save(0, target = record), save(1, png + byteArrayOf(42), record))
        val text = files.saveText(account, record, body, styles, placements)
        val done = files.publish(account, record, pages, text)
        assertEquals(0, done.pageCount); assertEquals(0, done.pagesDone)
        files.cleanupStaging(account, done)
        assertEquals(setOf("chapter.cbz", "manifest.json"), root.walkTopDown().filter { it.isFile }.map { it.name }.toSet())
        files.open(account, done).use { session ->
            assertEquals(body, session.text())
            assertEquals(placements, session.manifest.text!!.illustrations)
            val document = novelDocument(session.text(), session.manifest.text!!.styles, session.manifest.text!!.illustrations)
            assertEquals(novelDocument(body).revision, document.revision)
            assertEquals(styles, document.styles)
            session.page(1).use { assertArrayEquals(png + byteArrayOf(42), it.file.readBytes()) }
        }
        assertTrue(files.available(account, done)); assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun imageOnlyNovelsPublishARealZeroByteTextEntryAndResumeItWithoutReplacement() = runBlocking<Unit> {
        val record = novel()
        val pages = listOf(save(0, target = record), save(1, target = record))
        val placements = pages.map { NovelIllustration(0, it.pageId, "") }
        val text = files.saveText(account, record, "", illustrations = placements)
        assertEquals(0L, text.bytes); assertEquals(0L, text.crc32); assertEquals(extensionSha256(ByteArray(0)), text.sha256)
        assertEquals(text, files.saveText(account, record, "", illustrations = placements))
        val done = files.publish(account, record, pages, text)
        files.cleanupStaging(account, done)
        files.open(account, done).use { session ->
            assertEquals("", session.text())
            val document = novelDocument(session.text(), illustrations = session.manifest.text!!.illustrations)
            assertTrue(document.hasContent); assertEquals(2, document.illustrations.size)
            assertEquals(imageReadingAnchor(pages[1].pageId, 0.5), document.imageAnchorAt(750))
            session.page(0).use { assertArrayEquals(png, it.file.readBytes()) }
        }
    }

    @Test fun emptyDanglingAndSplitUnicodeIllustrationsCannotPublishOrDestroyStaging() = runBlocking<Unit> {
        val record = novel()
        unavailable { files.saveText(account, record, "") }
        unavailable { files.saveText(account, record, " \n", illustrations = listOf(NovelIllustration(0, null, ""))) }
        unavailable { files.saveText(account, record, "ab📚", illustrations = listOf(NovelIllustration(3, pageId(0), ""))) }
        val page = save(0, target = record)
        val text = files.saveText(account, record, "text", illustrations = listOf(NovelIllustration(0, pageId(1), "")))
        unavailable { files.publish(account, record, listOf(page), text) }
        assertTrue(owned("00000.image").isFile); assertTrue(owned("chapter.txt").isFile)
        assertFalse(root.walkTopDown().any { it.name == "manifest.json" || it.name == "chapter.cbz" || it.name.endsWith(".part") })
    }

    @Test fun completePagesRoundTripThroughStoredArchiveWithoutLoosePages() = runBlocking<Unit> {
        val second = png + byteArrayOf(42)
        val pages = listOf(save(0), save(1, second))
        assertEquals(pages[0], files.stagedPage(account, record, 0, pageId(0)))
        val done = files.publish(account, record, pages)
        assertTrue(files.available(account, done))
        assertEquals(ReadingDownloadStatus.DONE, done.status); assertEquals(2, done.pagesDone)
        assertEquals(owned("chapter.cbz").length(), done.bytes)
        assertEquals(extensionSha256(owned("manifest.json").readBytes()), done.artifactSha256)
        ZipFile(owned("chapter.cbz")).use { zip ->
            val entries = zip.entries().toList()
            assertEquals(listOf("00000.image", "00001.image"), entries.map { it.name })
            assertTrue(entries.all { it.method == java.util.zip.ZipEntry.STORED })
            assertArrayEquals(second, zip.getInputStream(entries[1]).use { it.readBytes() })
        }
        assertEquals(done, files.publish(account, record, pages))
        owned("00000.image").delete(); owned("00001.image").delete()
        files.open(account, done).use { session ->
            assertEquals(listOf(pageId(0), pageId(1)), session.manifest.pages.map { it.pageId })
            session.page(0).use { assertArrayEquals(png, it.file.readBytes()); assertEquals(1, it.width) }
            session.page(1).use { assertArrayEquals(second, it.file.readBytes()) }
            unavailable { session.page(-1) }; unavailable { session.page(2) }
        }
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun failedPackKeepsInputsAndGoodPublicationCannotBeOverwritten() = runBlocking<Unit> {
        val pages = listOf(save(0), save(1))
        val damaged = owned("00001.image")
        damaged.writeBytes(png + byteArrayOf(9))
        unavailable { files.publish(account, record, pages) }
        assertArrayEquals(png, owned("00000.image").readBytes())
        assertArrayEquals(png + byteArrayOf(9), damaged.readBytes())
        assertFalse(root.walkTopDown().any { it.name.endsWith(".part") || it.name == "manifest.json" })
        damaged.writeBytes(png)
        val done = files.publish(account, record, pages)
        val good = owned("chapter.cbz").readBytes()
        unavailable { save(0, png + byteArrayOf(1)) }
        unavailable { files.publish(account, record, pages.reversed()) }
        assertArrayEquals(good, owned("chapter.cbz").readBytes())
        files.open(account, done).use { it.page(0).close() }
    }

    @Test fun resumeRequiresTheSameResourceReceiptAndRepairsOnlyUnpublishedPages() = runBlocking<Unit> {
        val page = save(0)
        assertNull(files.stagedPage(account, record, 0, pageId(1)))
        assertEquals(page, files.stagedPage(account, record, 0, pageId(0)))
        owned("00000.image").writeBytes(byteArrayOf(1, 2, 3))
        unavailable { files.stagedPage(account, record, 0, pageId(0)) }
        assertEquals(page, save(0))
        owned("00000.image.json").delete()
        assertNull(files.stagedPage(account, record, 0, pageId(0)))
        assertEquals(page, save(0))
        val second = png + byteArrayOf(42)
        val replacement = images.stage(validate = {}) { it.write(second) }.use { files.savePage(account, record, 0, pageId(1), it) }
        assertNull(files.stagedPage(account, record, 0, pageId(0)))
        assertEquals(replacement, files.stagedPage(account, record, 0, pageId(1)))
        files.open(account, files.publish(account, record, listOf(replacement))).use { session ->
            session.page(0).use { assertArrayEquals(second, it.file.readBytes()) }
        }
    }

    @Test fun indexManifestAndArchiveMustAgreeAndCannotCrossAccounts() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        unavailable { files.open(account, done.copy(artifactSha256 = "0".repeat(64))) }
        unavailable { files.open(account, done.copy(pageCount = 2, pagesDone = 2)) }
        val archive = owned("chapter.cbz")
        val original = archive.readBytes(); val modified = archive.lastModified()
        archive.writeBytes(original.copyOf().also { it[35] = (it[35].toInt() xor 1).toByte() })
        archive.setLastModified(modified)
        unavailable { files.open(account, done) }
        archive.writeBytes(original)
        val other = AccountScope("profile", CloudBinding("another-account", "remote-profile"))
        val anotherOwner = ReadingChapterFiles(context, images) { }
        unavailable { anotherOwner.open(other, done) }
        files.open(account, done).use { it.page(0).close() }
    }

    @Test fun changedPayloadAndRetiredAccountCannotProduceAStagedPage() = runBlocking<Unit> {
        var active = true
        files = ReadingChapterFiles(context, images) { check(active && it == account) }
        val done = files.publish(account, record, listOf(save(0)))
        files.open(account, done).use { session ->
            active = false
            unavailable { session.page(0) }
            assertTrue(staging.listFiles().orEmpty().isEmpty())
            active = true
            val archive = owned("chapter.cbz"); val modified = archive.lastModified()
            val bytes = archive.readBytes()
            val signature = png.take(8).toByteArray()
            val offset = bytes.indices.first { index -> index + signature.size <= bytes.size && bytes.copyOfRange(index, index + signature.size).contentEquals(signature) }
            bytes[offset + png.size - 1] = 1
            archive.writeBytes(bytes); archive.setLastModified(modified)
            unavailable { session.page(0) }
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun closeCancelsBlockedReadsAndReleasesTheArchiveAfterReadersExit() = runBlocking<Unit> {
        val waiting = CompletableDeferred<Unit>(); var pause = false
        files = ReadingChapterFiles(context, images) {
            if (pause) { waiting.complete(Unit); awaitCancellation() }
        }
        val done = files.publish(account, record, listOf(save(0)))
        val session = files.open(account, done)
        pause = true
        val read = async(Dispatchers.Default) { session.page(0).close() }
        withTimeout(3000) { waiting.await(); session.close(); read.join() }
        assertTrue(read.isCancelled)
        session.close()
        unavailable { session.page(0) }
        assertTrue(staging.listFiles().orEmpty().isEmpty())
        assertTrue(owned("chapter.cbz").delete())
    }

    @Test fun canceledPackIsRetryableWithoutDeletingAnyPage() = runBlocking<Unit> {
        val pages = listOf(save(0), save(1))
        val started = CompletableDeferred<Unit>()
        var checks = 0
        files = ReadingChapterFiles(context, images) {
            if (++checks == 3) { started.complete(Unit); awaitCancellation() }
        }
        val task = async(Dispatchers.Default) { files.publish(account, record, pages) }
        withTimeout(3000) { started.await(); task.cancelAndJoin() }
        assertEquals(2, root.walkTopDown().count { it.isFile && it.name.endsWith(".image") })
        assertFalse(root.walkTopDown().any { it.name.endsWith(".part") })
        files = ReadingChapterFiles(context, images) { }
        files.open(account, files.publish(account, record, pages)).close()
    }

    @Test fun manifestRejectsUnsafeNamesDuplicateIdsAndImpossibleCounts() {
        val page = ReadingChapterPage(pageId(0), "00000.image", 1, "d".repeat(64), 0)
        fun invalid(block: () -> Unit) { try { block(); fail("Malformed manifest accepted") } catch (_: IllegalArgumentException) { } }
        for (name in listOf("../00000.image", "/00000.image", "dir/00000.image", "00000.image/", "00000.IMAGE")) invalid { page.copy(name = name) }
        invalid { page.copy(bytes = 0) }; invalid { page.copy(crc32 = -1) }
        invalid { page.copy(width = 1) }; invalid { page.copy(height = 1) }
        invalid { page.copy(width = 0, height = 1) }; invalid { page.copy(width = 100000, height = 100000) }
        invalid { ReadingChapterManifest(record.id, MediaKind.MANGA, emptyList(), 1, "e".repeat(64)) }
        invalid { ReadingChapterManifest(record.id, MediaKind.NOVEL, listOf(page), 1, "e".repeat(64)) }
        invalid { ReadingChapterManifest(record.id, MediaKind.MANGA, listOf(page, page.copy(name = "00001.image")), 2, "e".repeat(64)) }
    }

    @Test fun chapterRemovalIsConfinedAndRejectsUnexpectedEntriesBeforeDeletingAnything() = runBlocking<Unit> {
        val page = save(0)
        val directory = owned("00000.image").parentFile!!
        val foreign = File(directory, "foreign.keep").apply { writeText("keep") }
        unavailable { files.remove(account, record) }
        assertArrayEquals(png, owned("00000.image").readBytes()); assertEquals("keep", foreign.readText())
        assertTrue(foreign.delete())
        val done = files.publish(account, record, listOf(page))
        val unrelated = File.createTempFile("reading-unrelated-", ".txt", context.filesDir).apply { writeText("keep") }
        try {
            files.open(account, done).use { it.page(0).close() }
            files.remove(account, done)
            assertFalse(directory.exists()); assertEquals("keep", unrelated.readText())
        } finally { unrelated.delete() }
    }

    @Test fun archiveHandlesAreBoundedAndRemovalRetiresEveryOpenSession() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        val first = files.open(account, done)
        val second = files.open(account, done)
        val started = CompletableDeferred<Unit>()
        val third = async(Dispatchers.Default) { started.complete(Unit); files.open(account, done) }
        withTimeout(3000) { started.await() }
        assertNull(withTimeoutOrNull(150) { third.await() })
        first.close()
        val replacement = withTimeout(3000) { third.await() }
        files.remove(account, done)
        assertFalse(files.available(account, done))
        unavailable { second.page(0) }; unavailable { replacement.page(0) }
        assertFalse(root.walkTopDown().any { it.name == "chapter.cbz" })
        second.close(); replacement.close()
    }

    @Test fun schemaOneImageManifestsWithoutTextStillReadAndCommittedCleanupDropsOnlyDuplicates() = runBlocking<Unit> {
        val done = files.publish(account, record, listOf(save(0)))
        val manifest = owned("manifest.json")
        val value = kotlinx.serialization.json.Json.parseToJsonElement(manifest.readText()) as kotlinx.serialization.json.JsonObject
        val legacy = kotlinx.serialization.json.JsonObject(value - "text").toString().toByteArray(Charsets.UTF_8)
        manifest.writeBytes(legacy)
        val old = done.copy(artifactSha256 = com.anilili.data.extensions.extensionSha256(legacy))
        files.open(account, old).use { it.page(0).use { page -> assertArrayEquals(png, page.file.readBytes()) } }
        files.cleanupStaging(account, old)
        assertFalse(root.walkTopDown().any { it.name.endsWith(".image") || it.name.endsWith(".image.json") })
        files.open(account, old).use { it.page(0).use { page -> assertArrayEquals(png, page.file.readBytes()) } }
    }
}

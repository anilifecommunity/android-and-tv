package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.storage.AccountScope
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingNovelFilesTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val root get() = File(context.filesDir, "reading-chapters")
    private val account = AccountScope("profile", null)
    private lateinit var files: ReadingChapterFiles
    private val record: ReadingDownload get() {
        val source = MediaSourceRef("quickjs", "repository", "source", "novel", IdentityProvenance("fixture"))
        val ref = MediaRef(MediaKind.NOVEL, source.mediaKey(MediaKind.NOVEL), emptyList(), sourceRef = source)
        return ReadingDownload("a".repeat(64), ref, "chapter-1", "b".repeat(64), "Novel", "Chapter 1.5", ReadingDownloadStatus.DOWNLOADING,
            "c".repeat(32), 1, sourceOrdinal = "1.5")
    }
    private fun owned(name: String) = root.walkTopDown().single { it.isFile && it.name == name }
    private suspend fun unavailable(block: suspend () -> Unit) {
        try { block(); fail("Invalid novel accepted") } catch (failure: IOException) { assertFalse(failure.message.orEmpty().contains(root.path)) }
    }
    @Before fun start() {
        root.deleteRecursively()
        files = ReadingChapterFiles(context, SourceImageRepository(context, true, {}, broker = { error("Text must not invoke image HTTP") })) { check(it == account) }
    }
    @After fun stop() { root.deleteRecursively() }

    @Test fun unicodePlaintextRoundTripsWithExactOffsetsAndNoPageCounters() = runBlocking<Unit> {
        val body = "  First 👩🏽‍🚀 paragraph.\r\n\r\n第二段と café.\nLast.  "
        val text = files.saveText(account, record, body)
        assertEquals(text, files.saveText(account, record, body))
        val done = files.publish(account, record, emptyList(), text)
        assertEquals(0, done.pageCount); assertEquals(0, done.pagesDone); assertEquals(1.0, done.progress, 0.0)
        assertTrue(done.bytes > body.toByteArray(Charsets.UTF_8).size)
        assertTrue(files.available(account, done))
        files.open(account, done).use { session ->
            assertEquals(body, session.text()); unavailable { session.page(0) }
            assertEquals(novelDocument(body).revision, novelDocument(session.text()).revision)
        }
        assertEquals(done, files.publish(account, record, emptyList(), text))
        files.cleanupStaging(account, done)
        assertFalse(root.walkTopDown().any { it.name == "chapter.txt" })
        files.open(account, done).use { assertEquals(body, it.text()) }
        files.remove(account, done); assertFalse(files.available(account, done))
    }

    @Test fun completedPublicationRecoversWithoutSourceLocatorsAndCleanupRetainsDamagedArchiveInputs() = runBlocking<Unit> {
        assertNull(files.recoverPublished(account, record))
        val text = files.saveText(account, record, "Retained text")
        val done = files.publish(account, record, emptyList(), text)
        assertEquals(done, files.recoverPublished(account, record.copy(status = ReadingDownloadStatus.FAILED)))
        val archive = owned("chapter.cbz"); val bytes = archive.readBytes()
        archive.writeBytes(bytes.copyOf().also { it[35] = (it[35].toInt() xor 1).toByte() })
        unavailable { files.cleanupStaging(account, done) }
        assertEquals("Retained text", owned("chapter.txt").readText())
        unavailable { files.recoverPublished(account, record) }
        archive.writeBytes(bytes)
        assertEquals(done, files.recoverPublished(account, record))
        files.cleanupStaging(account, done)
    }

    @Test fun verifiedStylesRoundTripWithoutChangingTheTextRevisionOrOldPlaintextContract() = runBlocking<Unit> {
        val body = "First 📚 bold and italic."
        val styles = listOf(NovelInlineStyle(body.indexOf("bold"), body.indexOf("bold") + 4, bold = true),
            NovelInlineStyle(body.indexOf("italic"), body.indexOf("italic") + 6, italic = true))
        val resource = files.saveText(account, record, body, styles)
        val done = files.publish(account, record, emptyList(), resource)
        files.cleanupStaging(account, done)
        files.open(account, done).use { session ->
            assertEquals(styles, session.manifest.text!!.styles)
            assertEquals(body, session.text())
            assertEquals(novelDocument(body).revision, novelDocument(session.text(), session.manifest.text!!.styles).revision)
        }
        try { files.saveText(account, record.copy(id = "d".repeat(64), folderId = "d".repeat(32)), body,
            listOf(NovelInlineStyle(0, body.length + 1, bold = true))); fail("Styles escaped text") }
        catch (_: IOException) { }
    }

    @Test fun blankOversizedInvalidUnicodeAndEscapingResourceNamesAreRejected() = runBlocking<Unit> {
        for (body in listOf("", " \n\t", "\uD800", "x".repeat(MAX_CHAPTER_TEXT_BYTES + 1))) unavailable { files.saveText(account, record, body) }
        val text = files.saveText(account, record, "Valid")
        for (name in listOf("../chapter.txt", "/chapter.txt", "chapter.html", "sub/chapter.txt")) {
            try { text.copy(name = name); fail("Escaping text accepted") } catch (_: IllegalArgumentException) { }
        }
        unavailable { files.publish(account, record, emptyList()) }
        assertEquals("Valid", owned("chapter.txt").readText())
    }

    @Test fun strictUtf8IsRequiredEvenWhenAnImportedArtifactHasMatchingHashes() = runBlocking<Unit> {
        val text = files.saveText(account, record, "ab")
        val bad = byteArrayOf(0xc3.toByte(), 0x28)
        owned("chapter.txt").writeBytes(bad)
        val forged = text.copy(sha256 = extensionSha256(bad), crc32 = CRC32().apply { update(bad) }.value)
        val done = files.publish(account, record, emptyList(), forged)
        files.open(account, done).use { unavailable { it.text() } }
    }

    @Test fun failedAndCanceledPackingKeepTheStagedTextForRetry() = runBlocking<Unit> {
        val text = files.saveText(account, record, "Valid source")
        owned("chapter.txt").writeText("Changed text")
        unavailable { files.publish(account, record, emptyList(), text) }
        assertEquals("Changed text", owned("chapter.txt").readText())
        val fresh = files.saveText(account, record, "Valid source")
        val entered = CompletableDeferred<Unit>(); var checks = 0
        files = ReadingChapterFiles(context, SourceImageRepository(context, true, {})) {
            if (++checks == 2) { entered.complete(Unit); awaitCancellation() }
        }
        val work = async(Dispatchers.Default) { files.publish(account, record, emptyList(), fresh) }
        withTimeout(3000) { entered.await(); work.cancelAndJoin() }
        assertEquals("Valid source", owned("chapter.txt").readText())
        assertFalse(root.walkTopDown().any { it.name.endsWith(".part") })
    }
}

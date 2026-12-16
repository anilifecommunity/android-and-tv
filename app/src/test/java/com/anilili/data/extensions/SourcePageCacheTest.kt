package com.anilili.data.extensions

import android.app.Application
import coil.annotation.ExperimentalCoilApi
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourcePageCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = "a".repeat(64)
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
    private fun source() = temporary.newFile().apply { writeBytes(png) }
    private fun cache(bytes: Long = 32768) = SourcePageCache(temporary.newFolder(), bytes)

    @Test fun clearRetiresEntriesWithoutDeletingLiveDecoderSnapshotsOrTheSource() = runBlocking<Unit> {
        val cache = cache(); val source = source()
        val first = requireNotNull(cache.write(key, source) {})
        val second = requireNotNull(cache.read(key))
        val file = second.data.toFile()
        assertArrayEquals(png, file.readBytes())
        cache.clear(); assertNull(cache.read(key)); assertTrue(file.isFile)
        first.close(); assertTrue(file.isFile)
        second.close(); assertFalse(file.exists())
        assertArrayEquals(png, source.readBytes())
    }

    @Test fun corruptionAndMalformedReceiptsAreRemovedInsteadOfBeingReturned() = runBlocking<Unit> {
        val cache = cache(); val source = source()
        for (metadata in listOf(false, true)) {
            val saved = requireNotNull(cache.write(key, source) {})
            val path = if (metadata) saved.metadata.toFile() else saved.data.toFile()
            saved.close(); path.writeText("corrupt")
            assertNull(cache.read(key)); assertArrayEquals(png, source.readBytes())
        }
    }

    @Test fun cancelledReplacementAndOversizeInputPreserveGoodBytesAndAbortTheEditor() = runBlocking<Unit> {
        val cache = cache(); val source = source()
        requireNotNull(cache.write(key, source) {}).close()
        try { cache.write(key, source) { throw CancellationException("fixture") }; fail("Cancelled edit committed") }
        catch (_: CancellationException) { }
        requireNotNull(cache.read(key)).use { assertArrayEquals(png, it.data.toFile().readBytes()) }
        val large = temporary.newFile()
        RandomAccessFile(large, "rw").use { it.setLength(MAX_SOURCE_IMAGE_BYTES + 1L) }
        try { cache.write("b".repeat(64), large) {}; fail("Oversized edit committed") }
        catch (_: IllegalStateException) { }
        assertNull(cache.read("b".repeat(64)))
        requireNotNull(cache.read(key)).close()
    }

    @Test fun theDiskBudgetEvictsAnOversizeEntryAfterItsLastLeaseCloses() = runBlocking<Unit> {
        val cache = cache(64)
        val snapshot = requireNotNull(cache.write(key, source()) {})
        assertTrue(snapshot.data.toFile().exists()); snapshot.close()
        withTimeout(5000) {
            while (true) {
                val remaining = cache.read(key) ?: break
                remaining.close(); delay(10)
            }
        }
    }
}

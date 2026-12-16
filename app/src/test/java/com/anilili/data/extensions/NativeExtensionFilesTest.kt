package com.anilili.data.extensions

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeExtensionFilesTest {
    private lateinit var store: NativeExtensionFiles
    private lateinit var root: File
    private val original = "original working extension".toByteArray()
    private fun descriptor(bytes: ByteArray) = NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes))

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        store = NativeExtensionFiles(context)
        root = File(context.noBackupFilesDir, "native-extensions")
    }

    @After fun clean() {
        root.listFiles()?.forEach { assertTrue(it.delete()) }
        if (root.exists()) assertTrue(root.delete())
    }

    @Test fun largeNativeCodeUsesBoundedReadsAndSurvivesStagingClose() = runBlocking<Unit> {
        val bytes = ByteArray(2 * 1024 * 1024 + 271) { (it % 251).toByte() }
        var largestRead = 0; var closed = false
        val staged = store.stage(descriptor(bytes)) {
            object : ByteArrayInputStream(bytes) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    largestRead = maxOf(largestRead, length)
                    return super.read(buffer, offset, length)
                }
                override fun close() { closed = true; super.close() }
            }
        }
        assertTrue(closed); assertTrue(largestRead <= 64 * 1024)
        val installed = store.commit(staged)
        staged.close()
        assertFalse(installed.canWrite())
        assertEquals(installed, store.verifiedFile(descriptor(bytes)))
        assertEquals(extensionSha256(bytes), extensionSha256(installed.readBytes()))
    }

    @Test fun failedUpdatesNeverReplaceOrDeleteTheWorkingCode() = runBlocking<Unit> {
        val installed = store.stage(descriptor(original)) { original.inputStream() }.use { store.commit(it) }
        val replacement = "replacement extension".toByteArray()
        val wrongHash = descriptor(replacement).copy(sha256 = "0".repeat(64))
        assertTrue(runCatching { store.stage(wrongHash) { replacement.inputStream() } }.isFailure)
        assertTrue(runCatching { store.stage(descriptor(replacement)) { replacement.dropLast(1).toByteArray().inputStream() } }.isFailure)
        assertTrue(runCatching { store.stage(descriptor(replacement)) { (replacement + 0.toByte()).inputStream() } }.isFailure)
        assertEquals(installed, store.verifiedFile(descriptor(original)))
        assertEquals(listOf(installed), root.listFiles()!!.toList())
    }

    @Test fun endlessOversizedInputIsStoppedAfterOneExtraByteAndClosed() = runBlocking<Unit> {
        var read = 0; var closed = false
        val small = descriptor(byteArrayOf(1, 1, 1))
        assertTrue(runCatching {
            store.stage(small) {
                object : InputStream() {
                    override fun read(): Int = 1.also { read++ }
                    override fun close() { closed = true }
                }
            }
        }.isFailure)
        assertEquals(4, read); assertTrue(closed); assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancelledCopyClosesInputAndRemovesPartialCode() = runBlocking<Unit> {
        var closed = false
        val attempt = launch {
            val operation = currentCoroutineContext().job
            store.stage(descriptor(original)) {
                object : ByteArrayInputStream(original) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        return super.read(buffer, offset, length).also { operation.cancel() }
                    }
                    override fun close() { closed = true; super.close() }
                }
            }
        }
        attempt.join()
        assertTrue(attempt.isCancelled); assertTrue(closed); assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun inputFailureAndReadOnlyFailureLeaveNoLoadableFile() = runBlocking<Unit> {
        var closed = false
        assertTrue(runCatching {
            store.stage(descriptor(original)) {
                object : InputStream() {
                    override fun read(): Int = throw IOException("fixture")
                    override fun close() { closed = true }
                }
            }
        }.isFailure)
        assertTrue(closed)
        var opened = false
        val denied = NativeExtensionFiles(RuntimeEnvironment.getApplication()) { false }
        assertTrue(runCatching { denied.stage(descriptor(original)) { opened = true; original.inputStream() } }.isFailure)
        assertFalse(opened); assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun concurrentIdenticalPackagesShareBytesWithoutSharingStagingOwnership() = runBlocking<Unit> {
        val first = async { store.stage(descriptor(original)) { original.inputStream() } }
        val second = async { store.stage(descriptor(original)) { original.inputStream() } }
        val one = first.await(); val two = second.await()
        val installed = store.commit(one)
        assertEquals(installed, store.commit(two))
        one.close(); two.close()
        assertEquals(listOf(installed), root.listFiles()!!.toList())
        assertEquals(installed, store.verifiedFile(descriptor(original)))
    }

    @Test fun modifiedOrWritableInstalledCodeIsRejectedRatherThanRepaired() = runBlocking<Unit> {
        val installed = store.stage(descriptor(original)) { original.inputStream() }.use { store.commit(it) }
        assertTrue(installed.setWritable(true))
        assertTrue(runCatching { store.verifiedFile(descriptor(original)) }.isFailure)
        installed.writeBytes(ByteArray(original.size) { 1 })
        assertTrue(installed.setReadOnly())
        assertTrue(runCatching { store.verifiedFile(descriptor(original)) }.isFailure)
        assertTrue(runCatching {
            store.stage(descriptor(original)) { original.inputStream() }.use { store.commit(it) }
        }.isFailure)
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun abandonedStagingAndWrongStoreCannotAffectAnInstalledPackage() = runBlocking<Unit> {
        val staged = store.stage(descriptor(original)) { original.inputStream() }
        val other = NativeExtensionFiles(RuntimeEnvironment.getApplication())
        assertTrue(runCatching { other.commit(staged) }.isFailure)
        staged.close(); staged.close()
        assertTrue(root.listFiles()!!.isEmpty())
        assertTrue(runCatching { store.commit(staged) }.isFailure)
        assertTrue(runCatching { NativeExtensionArtifact(MAX_NATIVE_EXTENSION_BYTES + 1, "0".repeat(64)) }.isFailure)
        assertTrue(runCatching { NativeExtensionArtifact(1, "../file") }.isFailure)
    }

    @Test fun storageBudgetRejectsBeforeOpeningTheDownload() = runBlocking<Unit> {
        assertTrue(root.isDirectory || root.mkdirs())
        for (name in listOf("one.native", "two.native", "three.native", "four.native")) {
            java.io.RandomAccessFile(File(root, name), "rw").use { it.setLength(MAX_NATIVE_EXTENSION_BYTES) }
        }
        var opened = false
        assertTrue(runCatching { store.stage(descriptor(original)) { opened = true; original.inputStream() } }.isFailure)
        assertFalse(opened); assertEquals(4, root.listFiles()!!.size)
    }

    @Test fun unreviewedBytesAreIdentifiedWithoutPublishingOrGrantingTrust() = runBlocking<Unit> {
        val bytes = ByteArray(2 * 1024 * 1024 + 7) { (it % 113).toByte() }
        val staged = store.stageUnreviewed { bytes.inputStream() }
        assertEquals(descriptor(bytes), staged.artifact)
        assertTrue(runCatching { store.verifiedFile(staged.artifact) }.isFailure)
        staged.close()
        assertTrue(root.listFiles()!!.isEmpty())
        assertTrue(runCatching { store.stageUnreviewed { byteArrayOf().inputStream() } }.isFailure)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun knownDownloadLengthReservesOnlyItsBoundWhileUnknownLengthStillReservesTheMaximum() = runBlocking<Unit> {
        assertTrue(root.isDirectory || root.mkdirs())
        for ((name, bytes) in listOf("one.native" to 64L, "two.native" to 64L, "three.native" to 64L, "four.native" to 40L)) {
            java.io.RandomAccessFile(File(root, name), "rw").use { it.setLength(bytes * 1024 * 1024) }
        }
        var opened = false
        assertTrue(runCatching { store.stageUnreviewed { opened = true; original.inputStream() } }.isFailure)
        assertFalse(opened)
        store.stageUnreviewed(original.size.toLong()) { original.inputStream() }.use { assertEquals(descriptor(original), it.artifact) }
        assertEquals(4, root.listFiles()!!.size)
        assertTrue(runCatching { store.stageUnreviewed(1) { original.inputStream() } }.isFailure)
        assertTrue(runCatching { store.stageUnreviewed(MAX_NATIVE_EXTENSION_BYTES + 1) { original.inputStream() } }.isFailure)
        assertEquals(4, root.listFiles()!!.size)
    }

    @Test fun fullCurrentAndRollbackBudgetStillAllowsABoundedNextReview() = runBlocking<Unit> {
        assertTrue(root.isDirectory || root.mkdirs())
        for (name in listOf("current.native", "rollback.native"))
            java.io.RandomAccessFile(File(root, name), "rw").use { it.setLength(MAX_NATIVE_EXTENSION_BYTES) }
        store.stageUnreviewed { original.inputStream() }.use { assertEquals(descriptor(original), it.artifact) }
        assertEquals(2, root.listFiles()!!.size)
    }

    @Test fun garbageCollectionPreservesLiveStagesAndPinnedCodeAcrossStoreInstances() = runBlocking<Unit> {
        val artifact = descriptor(original)
        val installed = store.stage(artifact) { original.inputStream() }.use { store.commit(it) }
        val stage = store.stage(descriptor("pending".toByteArray())) { "pending".byteInputStream() }
        val other = NativeExtensionFiles(RuntimeEnvironment.getApplication())
        val operation = currentCoroutineContext()
        val lease = store.pin(artifact)
        try {
            assertEquals(0, other.collectWhileRegistryLocked(emptySet(), operation))
            assertTrue(installed.exists()); assertTrue(stage.file.exists())
            stage.close()
            assertEquals(0, other.collectWhileRegistryLocked(emptySet(), operation))
        } finally { stage.close(); lease.close(); lease.close() }
        assertEquals(1, other.collectWhileRegistryLocked(emptySet(), operation))
        assertFalse(installed.exists())
    }

    @Test fun retainedCorruptionIsPreservedWhileOnlyUnreferencedOwnedFilesAreRemoved() = runBlocking<Unit> {
        val artifact = descriptor(original)
        val installed = store.stage(artifact) { original.inputStream() }.use { store.commit(it) }
        assertTrue(installed.setWritable(true)); installed.writeBytes(byteArrayOf(1)); assertTrue(installed.setReadOnly())
        val abandoned = File(root, "stage-restarted-fixture.part").apply { writeText("abandoned") }
        assertEquals(1, store.collectWhileRegistryLocked(setOf(artifact.sha256), currentCoroutineContext()))
        assertTrue(installed.exists()); assertFalse(abandoned.exists())
        assertTrue(runCatching { store.pin(artifact) }.isFailure)
    }

    @Test fun unknownOrLinkedStorageAbortsBeforeDeletingAnyRecognizedOrphan() = runBlocking<Unit> {
        val installed = store.stage(descriptor(original)) { original.inputStream() }.use { store.commit(it) }
        val unknown = File(root, "unknown-private-fixture").apply { writeText("preserve") }
        assertTrue(runCatching { store.collectWhileRegistryLocked(emptySet(), currentCoroutineContext()) }.isFailure)
        assertTrue(installed.exists()); assertEquals("preserve", unknown.readText()); assertTrue(unknown.delete())
        val outside = File(RuntimeEnvironment.getApplication().cacheDir, "native-gc-outside-fixture").apply { writeText("outside") }
        val link = File(root, "e".repeat(64) + ".native")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
            assertTrue(runCatching { store.collectWhileRegistryLocked(emptySet(), currentCoroutineContext()) }.isFailure)
            assertTrue(installed.exists()); assertEquals("outside", outside.readText())
        } finally { java.nio.file.Files.deleteIfExists(link.toPath()); assertTrue(outside.delete()) }
        assertEquals(1, store.collectWhileRegistryLocked(emptySet(), currentCoroutineContext()))
    }

    @Test fun collectionSkipsBusyFileAdmissionWithoutBlockingTheRegistryOwner() = runBlocking<Unit> {
        val installed = store.stage(descriptor(original)) { original.inputStream() }.use { store.commit(it) }
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val download = async(Dispatchers.IO) {
            store.stageUnreviewed { entered.complete(Unit); release.await(); "next".byteInputStream() }
        }
        try {
            withTimeout(5000) { entered.await() }
            assertEquals(0, store.collectWhileRegistryLocked(emptySet(), currentCoroutineContext()))
            assertTrue(installed.exists())
        } finally { release.complete(Unit); download.await().close() }
        assertEquals(1, store.collectWhileRegistryLocked(emptySet(), currentCoroutineContext()))
    }

    @Test fun explicitRepairRequiresVerifiedBytesAndNoLiveCodeLease() = runBlocking<Unit> {
        val artifact = descriptor(original)
        val installed = store.stage(artifact) { original.inputStream() }.use { store.commit(it) }
        val lease = store.pin(artifact)
        assertTrue(installed.setWritable(true)); installed.writeText("damaged"); assertTrue(installed.setReadOnly())
        try {
            store.stage(artifact) { original.inputStream() }.use { staged ->
                assertTrue(runCatching { store.repair(staged) }.isFailure)
                assertEquals("damaged", installed.readText()); assertTrue(staged.file.exists())
            }
        } finally { lease.close() }
        val otherStore = NativeExtensionFiles(RuntimeEnvironment.getApplication())
        store.stage(artifact) { original.inputStream() }.use { staged ->
            assertTrue(runCatching { otherStore.repair(staged) }.isFailure)
            assertEquals("damaged", installed.readText())
            assertEquals(installed, store.repair(staged)); assertFalse(staged.file.exists())
        }
        assertEquals(installed, store.verifiedFile(artifact)); assertFalse(installed.canWrite())
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun failedRepairPreservesDamagedBytesAndHealthyCodeCannotBeReplaced() = runBlocking<Unit> {
        val artifact = descriptor(original)
        val installed = store.stage(artifact) { original.inputStream() }.use { store.commit(it) }
        store.stage(artifact) { original.inputStream() }.use { staged ->
            assertTrue(runCatching { store.repair(staged) }.isFailure)
            assertEquals(installed, store.verifiedFile(artifact)); assertTrue(staged.file.exists())
            assertTrue(installed.setWritable(true)); installed.writeText("recovery"); assertTrue(installed.setReadOnly())
            assertTrue(staged.file.setWritable(true)); staged.file.writeText("bad replacement"); assertTrue(staged.file.setReadOnly())
            assertTrue(runCatching { store.repair(staged) }.isFailure)
            assertEquals("recovery", installed.readText()); assertTrue(staged.file.exists())
        }
        assertEquals(1, root.listFiles()!!.size)
    }
}

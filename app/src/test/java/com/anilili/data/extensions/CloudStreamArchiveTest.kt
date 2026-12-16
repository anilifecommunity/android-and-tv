package com.anilili.data.extensions

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Archive metadata fixtures do not prove Android DEX execution or a working installed source. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CloudStreamArchiveTest {
    private lateinit var store: NativeExtensionFiles
    private lateinit var root: File
    private val pluginClass = "fixture.ExamplePlugin"
    private val manifest = """{"pluginClassName":"fixture.ExamplePlugin","version":7,"requiresResources":true}"""

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        store = NativeExtensionFiles(context)
        root = File(context.noBackupFilesDir, "native-extensions")
    }
    @After fun clean() {
        root.listFiles()?.forEach { assertTrue(it.delete()) }
        if (root.exists()) assertTrue(root.delete())
    }

    private fun zip(text: String = manifest, name: String = "manifest.json", extra: String? = null): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry()
            extra?.let { zip.putNextEntry(ZipEntry(it)); zip.write(byteArrayOf(1)); zip.closeEntry() }
        }
        return output.toByteArray()
    }
    private suspend fun inspect(bytes: ByteArray, expectedClass: String = pluginClass, version: Int? = 7): CloudStreamArchive {
        val artifact = NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes))
        store.stage(artifact) { bytes.inputStream() }.use { store.commit(it) }
        return CloudStreamArchive.inspect(store, artifact, expectedClass, version)
    }

    @Test fun exactReviewedMetadataIsReadWithoutInstantiatingPluginCode() = runBlocking<Unit> {
        val result = inspect(zip())
        assertEquals(pluginClass, result.pluginClassName); assertEquals(7, result.pluginVersion)
        assertTrue(result.requiresResources)
        assertFalse(inspect(zip("""{"pluginClassName":"fixture.ExamplePlugin","version":7}""")).requiresResources)
    }

    @Test fun stagedMetadataCanBeReviewedBeforeAnyCodeIsPublished() = runBlocking<Unit> {
        val staged = store.stageUnreviewed { zip().inputStream() }
        try {
            val result = CloudStreamArchive.inspectStaged(store, staged)
            assertEquals(pluginClass, result.pluginClassName); assertEquals(7, result.pluginVersion)
            assertEquals(staged.artifact, result.artifact)
            assertTrue(runCatching { store.verifiedFile(result.artifact) }.isFailure)
        } finally { staged.close() }
        assertTrue(runCatching { CloudStreamArchive.inspectStaged(store, staged) }.isFailure)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun nativeLegacyVersionsStayDistinctFromSignedFeedVersionRequirements() = runBlocking<Unit> {
        for (version in listOf(0, -1)) {
            assertEquals(version, inspect(zip(manifest.replace("\"version\":7", "\"version\":$version")), version = version).pluginVersion)
        }
        val bytes = zip(manifest.replace("\"version\":7,", ""))
        assertNull(inspect(bytes, version = null).pluginVersion)
        assertTrue(runCatching { inspect(bytes, version = 1) }.isFailure)
    }

    @Test fun manifestCannotSelectAnotherClassVersionOrAmbiguousResourceFlag() = runBlocking<Unit> {
        assertTrue(runCatching { inspect(zip(), "fixture.OtherPlugin") }.isFailure)
        assertTrue(runCatching { inspect(zip(), version = 8) }.isFailure)
        assertTrue(runCatching { inspect(zip(manifest.replace("true", "\"true\""))) }.isFailure)
        assertTrue(runCatching { inspect(zip(manifest.replace("7", "7.0"))) }.isFailure)
        assertTrue(runCatching { inspect(zip(manifest.replace("7", "7,\"version\":8"))) }.isFailure)
    }

    @Test fun missingAndOversizedManifestsDoNotBecomeLoadablePackages() = runBlocking<Unit> {
        assertTrue(runCatching { inspect(zip(name = "other.json")) }.isFailure)
        assertTrue(runCatching { inspect(zip(" ".repeat(32 * 1024 + 1))) }.isFailure)
        assertTrue(runCatching { inspect(byteArrayOf(1, 2, 3)) }.isFailure)
        assertTrue(runCatching { inspect(zip().dropLast(1).toByteArray()) }.isFailure)
    }

    @Test fun archiveEntriesMustBeUniqueAndRelative() = runBlocking<Unit> {
        for (entry in listOf("../code.dex", "/code.dex", "dir/../code.dex", "dir\\code.dex")) {
            assertTrue(entry, runCatching { inspect(zip(extra = entry)) }.isFailure)
        }
        // ZipOutputStream forbids duplicates, so patch equal-length local/directory entry names.
        val bytes = zip(extra = "manifesx.json")
        val from = "manifesx.json".toByteArray(); val to = "manifest.json".toByteArray()
        for (at in 0..bytes.size - from.size) {
            if (from.indices.all { bytes[at + it] == from[it] }) to.copyInto(bytes, at)
        }
        assertTrue(runCatching { inspect(bytes) }.isFailure)
    }

    @Test fun directoryEntryCountAndMultiDiskClaimsAreRejectedBeforeIndexing() = runBlocking<Unit> {
        val oversized = zip(); val end = oversized.size - 22
        oversized[end + 8] = 0xff.toByte(); oversized[end + 9] = 0x7f
        oversized[end + 10] = 0xff.toByte(); oversized[end + 11] = 0x7f
        assertTrue(runCatching { inspect(oversized) }.isFailure)
        val split = zip(); split[split.size - 22 + 4] = 1
        assertTrue(runCatching { inspect(split) }.isFailure)
    }

    @Test fun oversizedCodeEntryIsRejectedBeforeAClassLoaderCouldAllocateIt() = runBlocking<Unit> {
        val bytes = zip(extra = "classes.dex")
        var patched = false
        for (at in 0..bytes.size - 46) {
            if (bytes[at] == 0x50.toByte() && bytes[at + 1] == 0x4b.toByte()
                && bytes[at + 2] == 1.toByte() && bytes[at + 3] == 2.toByte()) {
                val nameSize = (bytes[at + 28].toInt() and 255) or ((bytes[at + 29].toInt() and 255) shl 8)
                if (at + 46 + nameSize <= bytes.size && bytes.copyOfRange(at + 46, at + 46 + nameSize).toString(Charsets.UTF_8) == "classes.dex") {
                    val size = MAX_NATIVE_EXTENSION_BYTES + 1
                    for (i in 0..3) bytes[at + 24 + i] = (size ushr (i * 8)).toByte()
                    patched = true
                }
            }
        }
        assertTrue(patched); assertTrue(runCatching { inspect(bytes) }.isFailure)
    }
}

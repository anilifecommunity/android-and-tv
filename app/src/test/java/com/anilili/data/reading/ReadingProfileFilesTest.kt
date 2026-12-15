package com.anilili.data.reading

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.storage.AccountScope
import com.anilili.data.storage.CloudBinding
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReadingProfileFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val binding = CloudBinding("account", "remote")
    private val scopes get() = setOf("guest", "local-profile", binding.scope)
    private fun chapter(profile: String, binding: CloudBinding? = null) =
        File(temporary.root, "reading-chapters/${readingScopeOwnerKey(AccountScope(profile, binding))}/${"a".repeat(32)}").apply { assertTrue(mkdirs()) }

    @Test fun ownerHashStaysCompatibleAndCleanupKeepsOtherProfilesAndGlobalFiles() {
        val guest = AccountScope("removed", null)
        assertEquals(extensionSha256("[\"removed\",null,null]".toByteArray()), readingScopeOwnerKey(guest))
        val first = chapter("removed"); File(first, "chapter.cbz").writeText("fixture")
        val second = chapter("removed", binding); File(second, "00000.image.json.part").writeText("fixture")
        val retained = chapter("active"); val retainedFile = File(retained, "chapter.txt").apply { writeText("retained") }
        val packages = File(temporary.root, "source-packages").apply { mkdirs() }
        File(packages, "entry.js").writeText("retained")
        ReadingProfileFiles.remove(temporary.root, "removed", scopes) { "active" }
        assertFalse(first.parentFile!!.exists()); assertFalse(second.parentFile!!.exists())
        assertEquals("retained", retainedFile.readText()); assertEquals("retained", File(packages, "entry.js").readText())
        ReadingProfileFiles.remove(temporary.root, "removed", scopes) { "active" }
    }

    @Test fun activeProfileAndUnknownFilesFailWithoutFollowingOrDeletingThem() {
        val directory = chapter("removed")
        val known = File(directory, "chapter.txt").apply { writeText("retained") }
        try { ReadingProfileFiles.remove(temporary.root, "removed", scopes) { "removed" }; fail("Active profile removed") }
        catch (_: IllegalStateException) { }
        val unknown = File(directory, "unknown.bin").apply { writeText("retained") }
        try { ReadingProfileFiles.remove(temporary.root, "removed", scopes) { "active" }; fail("Unknown file removed") }
        catch (_: IllegalStateException) { }
        assertEquals("retained", known.readText()); assertEquals("retained", unknown.readText())
        try { ReadingProfileFiles.remove(temporary.root, "..", scopes) { "active" }; fail("Traversal admitted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun symlinkedChapterCannotDeleteAnotherOwnersFiles() {
        val outside = temporary.newFolder("outside")
        val retained = File(outside, "chapter.txt").apply { writeText("retained") }
        val owner = File(temporary.root, "reading-chapters/${readingScopeOwnerKey(AccountScope("removed", null))}").apply { assertTrue(mkdirs()) }
        try { Files.createSymbolicLink(File(owner, "a".repeat(32)).toPath(), outside.toPath()) }
        catch (error: Exception) { assumeNoException(error); return }
        try { ReadingProfileFiles.remove(temporary.root, "removed", scopes) { "active" }; fail("Symlink followed") }
        catch (_: IllegalStateException) { }
        assertEquals("retained", retained.readText())
    }

    @Test fun activationDuringRemovalStopsBeforeUnlinkingTheNewlyActiveProfilesBytes() {
        val directory = chapter("removed")
        val file = File(directory, "chapter.txt").apply { writeText("retained") }
        var checks = 0
        try { ReadingProfileFiles.remove(temporary.root, "removed", scopes) { if (++checks < 3) "active" else "removed" }; fail("Activation ignored") }
        catch (_: IllegalStateException) { }
        assertEquals("retained", file.readText())
    }
}

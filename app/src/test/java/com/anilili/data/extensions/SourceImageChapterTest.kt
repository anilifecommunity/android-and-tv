package com.anilili.data.extensions

import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

/** Inert engine fixture: no provider, HTTP, credential or Android decoder work. */
internal class FixtureOwnedImageChapter(
    private val handle: String = "fixture",
    private val events: MutableList<String> = mutableListOf(),
    private val pageCount: Int = 1,
    private val writer: suspend (OutputStream) -> Unit = { it.write(byteArrayOf(1)) },
) : SourceImageChapter {
    override val generation = "fixture-generation:$handle"
    private var authority: SourceResourceAuthority? = null
    private var verify: (suspend () -> Unit)? = null
    private var onClose: (() -> Unit)? = null
    var bound = 0; private set
    var copies = 0; private set
    var joined = 0; private set
    var closed = false; private set
    override fun bind(owner: SourceResourceAuthority, verify: suspend () -> Unit, onClose: () -> Unit) {
        check(!closed && authority == null)
        authority = owner; this.verify = verify; this.onClose = onClose; bound++
    }
    override fun images(): List<SourcePageImage> {
        check(!closed)
        val owner = requireNotNull(authority)
        return List(pageCount) { SourcePageImage("owned-fixture:$handle:$it", Headers.Builder().build(), owner, SourceImagePage(this, it)) }
    }
    override suspend fun validate() { check(!closed); requireNotNull(verify).invoke() }
    override suspend fun copy(index: Int, output: OutputStream) {
        require(index in 0 until pageCount)
        validate(); copies++; writer(output); validate()
    }
    override fun close() {
        if (!closed) { closed = true; events += "close:$handle"; onClose?.invoke() }
    }
    override suspend fun closeAndJoin() { close(); joined++; events += "join:$handle" }
    // Equal chapter metadata must never collapse two distinct retained resource handles.
    override fun equals(other: Any?) = other is FixtureOwnedImageChapter
    override fun hashCode() = 1
}

class SourceImageChapterTest {
    private fun authority() = SourceResourceAuthority(InstalledExtensionSource("a".repeat(64), "https://source.example/",
        "quickjs:fixture", "Fixture", "1", 1, "b".repeat(64), 1, true, null), "profile", "c".repeat(64), "d".repeat(64))

    @Test fun distinctHandlesWithEqualMetadataAllCloseBeforeAnyJoinAndRepeatedPagesShareOneCleanup() = runBlocking<Unit> {
        val events = mutableListOf<String>()
        val first = FixtureOwnedImageChapter("first", events, pageCount = 2)
        val second = FixtureOwnedImageChapter("second", events)
        first.bind(authority(), {}, {}); second.bind(authority(), {}, {})
        assertEquals(first, second)
        closeSourcePageResourcesAndJoin(first.images() + second.images())
        assertEquals(listOf("close:first", "close:second", "join:first", "join:second"), events)
        assertTrue(first.closed && second.closed)
        assertEquals(1, first.joined); assertEquals(1, second.joined)
    }

    @Test fun immediateReaderExitClosesEachHandleAndPageHandlesDoNotGrantAuthority() {
        val chapter = FixtureOwnedImageChapter(pageCount = 2)
        assertTrue(runCatching { chapter.images() }.isFailure)
        chapter.bind(authority(), {}, {})
        closeSourcePageResources(chapter.images())
        assertTrue(chapter.closed); assertEquals(0, chapter.joined)
        assertTrue(runCatching { SourceImagePage(chapter, -1) }.isFailure)
        assertEquals("OwnedSourceImagePage", SourceImagePage(chapter, 0).toString())
    }
}

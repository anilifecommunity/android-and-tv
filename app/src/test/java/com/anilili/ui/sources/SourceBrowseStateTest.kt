package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import org.junit.Assert.*
import org.junit.Test

class SourceBrowseStateTest {
    private fun ref(id: String, kind: MediaKind = MediaKind.MANGA): MediaRef {
        val source = MediaSourceRef("quickjs", "fixture", "fixture", id, IdentityProvenance("test"))
        return MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
    }
    private fun item(id: String, adult: Boolean? = false, title: String = id) = SourceMediaItem("profile", "a".repeat(64),
        ref(id), "https://source.example/$id", title, null, null, null, emptyList(), null,
        adult, null, null, null, null, null, emptyList())

    @Test fun filteredPagesKeepSourcePagination() {
        val page = SourceMediaPage(listOf(item("adult", true), item("unknown", null)), true)
        val hidden = SourceBrowseState().withPage(page, 1, true)
        assertTrue(hidden.items.isEmpty())
        assertTrue(hidden.more)
        assertEquals(1, hidden.page)
        val unknownPaging = SourceBrowseState().withPage(SourceMediaPage(page.items, null), 1, true)
        assertTrue(unknownPaging.more)
        assertFalse(hidden.withPage(SourceMediaPage(emptyList(), false), 2, true).more)
        assertEquals(2, SourceBrowseState().withPage(page, 1, false).items.size)
    }

    @Test fun exactIdentityDedupKeepsOrderAndLatestMetadata() {
        val before = SourceBrowseState().withPage(SourceMediaPage(listOf(item("a"), item("b")), true), 1, true)
        val after = before.withPage(SourceMediaPage(listOf(item("b", title = "new"), item("c")), false), 2, true)
        assertEquals(listOf("a", "new", "c"), after.items.map { it.title })
        assertFalse(after.more)
        assertEquals(listOf("replacement"), after.withPage(SourceMediaPage(listOf(item("replacement")), false), 1, true).items.map { it.title })
        val otherKind = item("b").let { SourceMediaItem(it.profileId, it.configurationSha256, ref("b", MediaKind.COMIC), it.locator,
            it.title, null, null, null, emptyList(), null, false, null, null, null, null, null, emptyList()) }
        assertEquals(3, before.withPage(SourceMediaPage(listOf(otherKind), false), 2, true).items.size)
    }

    @Test fun retentionIsBoundedWithoutReordering() {
        val full = SourceBrowseState().withPage(SourceMediaPage((1..2001).map { item("item-$it") }, true), 1, true)
        assertEquals(2000, full.items.size)
        assertEquals("item-1", full.items.first().title)
        assertEquals("item-2000", full.items.last().title)
        assertFalse(full.more)
        assertNotNull(full.message)
        val pageLimit = SourceBrowseState().withPage(SourceMediaPage(listOf(item("last")), true), 10_000, true)
        assertFalse(pageLimit.more)
        assertNotNull(pageLimit.message)
    }
}

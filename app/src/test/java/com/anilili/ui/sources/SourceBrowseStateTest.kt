package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import com.anilili.data.settings.ComicFormat
import org.junit.Assert.*
import org.junit.Test

class SourceBrowseStateTest {
    private fun ref(id: String, kind: MediaKind = MediaKind.MANGA, format: String? = null): MediaRef {
        val source = MediaSourceRef("quickjs", "fixture", "fixture", id, IdentityProvenance("test"))
        return MediaRef(kind, source.mediaKey(kind), emptyList(), format = format, sourceRef = source)
    }
    private fun item(id: String, adult: Boolean? = false, title: String = id, kind: MediaKind = MediaKind.MANGA, format: String? = null) = SourceMediaItem("profile", "a".repeat(64),
        ref(id, kind, format), "https://source.example/$id", title, null, null, null, emptyList(), null,
        adult, null, null, null, null, null, emptyList())

    @Test fun resumeRequiresTheExactUnambiguousSourceUnitAndConfiguration() {
        val title = item("series")
        fun unit(id: String = "special-12.5", parent: SourceMediaItem = title, unavailable: String? = null,
            profile: String = parent.profileId, configuration: String? = parent.configurationSha256) = SourceMediaUnit(profile, configuration,
            parent.ref, id, "https://source.example/chapter", "Same label", "12.5", null, null, null, null, null, null, unavailable)
        val exact = unit()
        assertSame(exact, sourceResumeUnit(listOf(unit("12"), exact, unit("13")), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(unit("12.5")), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(unit(parent = item("another-edition"))), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(exact, unit()), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(unit(unavailable = "Unavailable")), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(unit(profile = "other")), title, exact.unitId))
        assertNull(sourceResumeUnit(listOf(unit(configuration = "b".repeat(64))), title, exact.unitId))
    }

    @Test fun contentFiltersKeepRawPaginationAndRequireDeclaredReadingClassification() {
        val selection = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHWA)
        val foreign = SourceMediaPage(listOf(item("unknown"), item("webtoon", format = "WEBTOON")), true)
        val first = SourceBrowseState().withPage(foreign, 1, true, selection)
        assertTrue(first.items.isEmpty()); assertTrue(first.more)
        val second = first.withPage(SourceMediaPage(listOf(item("manhwa", format = "MANHWA")), false), 2, true, selection)
        assertEquals(listOf("manhwa"), second.items.map { it.title }); assertFalse(second.more)
        val video = SourceMediaPage(listOf(item("movie", kind = MediaKind.MOVIE), item("series", kind = MediaKind.TV)), false)
        assertEquals(listOf("series"), SourceBrowseState().withPage(video, 1, true,
            ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV)).items.map { it.title })
    }

    @Test fun latestMetadataEvictsAnOldVisibleVersionInsteadOfKeepingStaleAgeOrFormatClaims() {
        val selection = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHWA)
        for (adult in listOf(true, null)) {
            val first = SourceBrowseState().withPage(SourceMediaPage(listOf(item("same", format = "MANHWA")), true), 1, true, selection)
            val updated = first.withPage(SourceMediaPage(listOf(item("same", adult, format = "MANHWA")), false), 2, true, selection)
            assertTrue(updated.items.isEmpty())
        }
        val first = SourceBrowseState().withPage(SourceMediaPage(listOf(item("same", format = "MANHWA")), true), 1, true, selection)
        val updated = first.withPage(SourceMediaPage(listOf(item("same", format = "WEBTOON")), false), 2, true, selection)
        assertTrue(updated.items.isEmpty())
        assertTrue(first.withPage(SourceMediaPage(emptyList(), false), 2, true, ContentSelection(ContentMode.MOVIE_TV)).items.isEmpty())
    }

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

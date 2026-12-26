package com.anilili.ui.sources

import com.anilili.data.library.SourceLibraryEntry
import com.anilili.data.library.SourceLibraryPage
import com.anilili.data.model.IdentityProvenance
import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaSourceRef
import com.anilili.data.storage.VideoPosition
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MovieLibraryTest {
    @Test fun randomPicksRespectTheMovieModeAndAvoidImmediateRepeats() = runBlocking<Unit> {
        val last = row("Already shown", "1")
        val next = row("Next", "2", kind = MediaKind.TV)
        val anime = row("Other mode", "3", kind = MediaKind.ANIME)
        val pages = mapOf(0 to SourceLibraryPage(listOf(anime, last), 4),
            4 to SourceLibraryPage(listOf(next, last.copy(saved = false)), null))
        assertSame(next, pickSavedMovie(last) { pages.getValue(it) })
        assertSame(last, pickSavedMovie(last) { SourceLibraryPage(listOf(last), null) })
        assertNull(pickSavedMovie(null) { SourceLibraryPage(listOf(anime, next.copy(saved = false)), null) })
    }

    private fun row(title: String, id: String, watched: Long? = null, kind: MediaKind = MediaKind.MOVIE): SourceLibraryEntry {
        val source = MediaSourceRef("quickjs", "repository", "fixture", id, IdentityProvenance("fixture"))
        val ref = MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
        return SourceLibraryEntry(ref, title, "CURRENT", false, true, "unit", watched)
    }

    @Test fun titleOrderScansPastEmptyFilteredPagesAndUsesLookahead() = runBlocking {
        val a = row("alpha", "1")
        val b = row("Bravo", "2")
        val c = row("Charlie", "3")
        val pages = mapOf(
            0 to SourceLibraryPage(listOf(c), 18),
            18 to SourceLibraryPage(emptyList(), 62),
            62 to SourceLibraryPage(listOf(b, a), null),
        )
        val page = sortedMovieLibraryWindow(MovieLibraryOrder.TITLE, null, 2) { pages.getValue(it) }
        assertEquals(listOf(a, b), page.page.entries)
        assertTrue(page.more)
        val next = sortedMovieLibraryWindow(MovieLibraryOrder.TITLE, b, 2) { pages.getValue(it) }
        assertEquals(listOf(c), next.page.entries)
        assertFalse(next.more)
        val reverse = sortedMovieLibraryWindow(MovieLibraryOrder.REVERSE_TITLE, null, 3) { pages.getValue(it) }
        assertEquals(listOf(c, b, a), reverse.page.entries)
        assertFalse(reverse.more)
    }

    @Test fun equalTitlesAndDatesStaySeparateAcrossKindsAndSourceIds() = runBlocking {
        val rows = listOf(row("Twin", "a", 5), row("Twin", "b", 5), row("Twin", "a", 5, MediaKind.TV))
        for (order in listOf(MovieLibraryOrder.TITLE, MovieLibraryOrder.REVERSE_TITLE, MovieLibraryOrder.WATCHED)) {
            val found = mutableListOf<SourceLibraryEntry>()
            repeat(rows.size) { index ->
                val next = sortedMovieLibraryWindow(order, found.lastOrNull(), 1) {
                    SourceLibraryPage(if (index % 2 == 0) rows else rows.reversed(), null)
                }
                found += next.page.entries.single()
                assertEquals(index < rows.lastIndex, next.more)
            }
            assertEquals(rows.toSet(), found.toSet())
        }
    }

    @Test fun lastWatchedPutsUnplayedBookmarksAfterRecentPlayback() = runBlocking {
        val never = row("A", "1")
        val old = row("B", "2", 1L)
        val recent = row("C", "3", 99L)
        val sorted = sortedMovieLibraryWindow(MovieLibraryOrder.WATCHED, null) {
            SourceLibraryPage(listOf(never, old, recent), null)
        }
        assertEquals(listOf(recent, old, never), sorted.page.entries)
    }

    @Test fun completionIsScopedToTheLastUnitAndUnknownDurationHasNoFakeTotal() {
        assertEquals("Resume movie · 1:01:02 / 2:00:00",
            movieLibraryPlayLabel(MediaKind.MOVIE, VideoPosition(3_662_000, 7_200_000, false)))
        assertEquals("Resume episode · 2:01", movieLibraryPlayLabel(MediaKind.TV, VideoPosition(121_000, 0, false)))
        assertEquals("Replay last episode", movieLibraryPlayLabel(MediaKind.TV, VideoPosition(120, 120, true)))
        assertEquals("Watch again", movieLibraryPlayLabel(MediaKind.MOVIE, VideoPosition(120, 120, true)))
        assertEquals("Play last episode", movieLibraryPlayLabel(MediaKind.TV, null))
        assertEquals("Play movie", movieLibraryPlayLabel(MediaKind.MOVIE, VideoPosition(0, 120, false)))
    }
}

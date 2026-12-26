package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.VideoPosition
import org.junit.Assert.*
import org.junit.Test

class MovieDetailsPolicyTest {
    private fun unit(id: String, season: Long? = 1, ordinal: String? = "1", kind: MediaKind = MediaKind.TV,
        blocked: Boolean = false): SourceMediaUnit {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val media = MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
        return SourceMediaUnit("profile", null, media, id, "private-$id", "Title $id", ordinal, season,
            null, null, null, null, null, if (blocked) "Region" else null)
    }

    private val partial = VideoPosition(3_661_999, 7_200_000, false)
    private val watched = VideoPosition(1000, 1000, true)

    @Test fun clocksAndActionsDoNotConfuseCompletionWithResume() {
        assertEquals("0:00", movieTimeLabel(-1))
        assertEquals("59:59", movieTimeLabel(3_599_999))
        assertEquals("Resume at 1:01:01", movieActionLabel(true, partial))
        assertEquals("Watch movie again", movieActionLabel(true, watched))
        assertEquals("Play episode", movieActionLabel(false, null))
    }

    @Test fun onlyAnExplicitResumeSelectsOneOfSeveralCuts() {
        val cut = unit("directors", null, null, MediaKind.MOVIE)
        val other = unit("theatrical", null, null, MediaKind.MOVIE)
        val cuts = listOf(cut, other)
        assertNull(moviePrimaryUnit(cuts, emptyMap()))
        assertNull(moviePrimaryUnit(cuts, mapOf(cut.unitId to watched)))
        assertSame(cut, moviePrimaryUnit(cuts, mapOf(cut.unitId to partial)))
        assertSame(other, moviePrimaryUnit(listOf(other), mapOf(cut.unitId to partial)))
    }

    @Test fun continueMostRecentEpisodeOrAdvanceAcrossSeasons() {
        val first = unit("first")
        val second = unit("second", 2)
        val episodes = listOf(second, first)
        assertSame(first, moviePrimaryUnit(episodes, emptyMap()))
        assertSame(second, moviePrimaryUnit(episodes, mapOf("first" to watched)))
        assertSame(first, moviePrimaryUnit(episodes, linkedMapOf("first" to partial, "second" to partial)))
        assertNull(moviePrimaryUnit(listOf(first, unit("duplicate", ordinal = "1.0")), emptyMap()))
        assertNull(moviePrimaryUnit(listOf(unit("missing", blocked = true)), emptyMap()))
    }

    @Test fun blockedNextEpisodeIsNotSkippedAndSpecialsDoNotDisplaceThePilot() {
        val first = unit("first")
        val gap = unit("blocked", ordinal = "2", blocked = true)
        val third = unit("third", ordinal = "3")
        assertNull(moviePrimaryUnit(listOf(first, gap, third), mapOf("first" to watched)))
        assertSame(first, moviePrimaryUnit(listOf(unit("special", 0), first), emptyMap()))
    }

    @Test fun continueShelfDoesNotOfferCompletedFilmsOrResetPositions() {
        assertNull(movieContinueLabel(MediaKind.MOVIE, watched))
        assertNull(movieContinueLabel(MediaKind.TV, VideoPosition(0, 200, false)))
        assertEquals("Resume · 1:01:01", movieContinueLabel(MediaKind.MOVIE, partial))
        assertEquals("View episodes", movieContinueLabel(MediaKind.TV, watched))
    }

    @Test fun seasonsTextAndWatchedFiltersComposeInNumericOrder() {
        val pilot = unit("pilot")
        val tenth = unit("tenth", ordinal = "10")
        val second = unit("second", ordinal = "2")
        val episodes = listOf(tenth, unit("extra", 0), pilot, second)
        val positions = mapOf("pilot" to watched, "second" to partial)
        fun shown(filter: MovieWatchFilter, query: String = "", reverse: Boolean = false) =
            filterMovieUnits(episodes, positions, filter, 1, query, reverse)
        assertEquals(listOf(second, tenth), shown(MovieWatchFilter.UNWATCHED))
        assertEquals(listOf(second), shown(MovieWatchFilter.STARTED))
        assertEquals(listOf(pilot), shown(MovieWatchFilter.DONE, "PILOT"))
        assertEquals(listOf(tenth, second, pilot), shown(MovieWatchFilter.ALL, reverse = true))
        assertTrue(shown(MovieWatchFilter.ALL, "no such episode").isEmpty())
    }
}

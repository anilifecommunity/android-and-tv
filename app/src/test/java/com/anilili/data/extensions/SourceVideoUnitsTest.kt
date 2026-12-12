package com.anilili.data.extensions

import com.anilili.data.model.*
import org.junit.Assert.*
import org.junit.Test

class SourceVideoUnitsTest {
    private fun unit(id: String, season: Long? = 1, number: String? = "1", group: String? = null,
        kind: MediaKind = MediaKind.TV, profile: String = "profile", config: String = "a".repeat(64)): SourceMediaUnit {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val media = MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
        return SourceMediaUnit(profile, config, media, id, "private-$id", "Episode $id", number, season, group, null, null, null, null, null)
    }

    @Test fun explicitSeasonsFractionsAndSpecialsSortNumericallyWithoutRenumbering() {
        val rows = listOf(unit("s2", 2, "1"), unit("s1e10", 1, "10"), unit("s1e2", 1, "2"),
            unit("fraction", 1, "1.5"), unit("special", 0, "1"), unit("unknown", null, "1"))
        assertEquals(listOf("special", "fraction", "s1e2", "s1e10", "s2", "unknown"), orderedSourceVideoUnits(rows).map { it.unitId })
        assertEquals("1.5", rows[3].ordinal)
        val extra = unit("extra", 1, null)
        assertEquals(listOf(rows[1], extra, rows[2]), orderedSourceVideoUnits(listOf(rows[1], extra, rows[2])))
        val manga = listOf(unit("2", number = "2", kind = MediaKind.MANGA), unit("1", kind = MediaKind.MANGA))
        assertEquals(manga, orderedSourceVideoUnits(manga))
    }

    @Test fun nextAndPreviousStayInTheEditionAndRespectSourceSeasonBoundaries() {
        val first = unit("first", number = "1.5", group = "A")
        val second = unit("second", number = "2", group = "A")
        val nextSeason = unit("next-season", season = 2, group = "A")
        val otherEdition = unit("other", number = "1.6", group = "B")
        val unknown = unit("unknown", season = null, number = "3", group = "A")
        val rows = listOf(nextSeason, second, otherEdition, unknown, first)
        assertEquals(null to second, sourceVideoNeighbours(rows, first))
        assertEquals(first to nextSeason, sourceVideoNeighbours(rows, second))
        assertEquals(second to null, sourceVideoNeighbours(rows, nextSeason))
        assertEquals(null to null, sourceVideoNeighbours(rows, unknown))
    }

    @Test fun ambiguousPositionsAndForeignScopesCannotBeChosenAutomatically() {
        val first = unit("first")
        val second = unit("second", number = "2")
        val conflicting = unit("conflict", number = "2.0")
        val otherProfile = unit("profile", number = "1.5", profile = "other")
        val otherConfig = unit("config", number = "1.5", config = "b".repeat(64))
        assertEquals(null to null, sourceVideoNeighbours(listOf(first, second, conflicting, otherProfile, otherConfig), first))
        assertEquals(null to second, sourceVideoNeighbours(listOf(first, second, second, otherProfile, otherConfig), first))
        val unnumbered = unit("extra", number = null)
        assertEquals(null to null, sourceVideoNeighbours(listOf(first, unnumbered, second), unnumbered))
        val movie = unit("movie", kind = MediaKind.MOVIE)
        assertEquals(null to null, sourceVideoNeighbours(listOf(movie), movie))
    }
}

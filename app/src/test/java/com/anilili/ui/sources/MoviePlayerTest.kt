package com.anilili.ui.sources

import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.settings.DefaultQuality
import com.anilili.ui.watch.openSubtitlesDefaults
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test

class MoviePlayerTest {
    private fun unit(
        title: String,
        season: Long? = 1,
        ordinal: String? = "1",
        kind: MediaKind = MediaKind.TV,
        profile: String = "profile",
        config: String = "a".repeat(64),
        unavailable: String? = null,
    ): SourceMediaUnit {
        val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
        val media = MediaRef(kind, source.mediaKey(kind), emptyList(), sourceRef = source)
        val id = title.replace(Regex("[^a-zA-Z0-9]"), "-")
        return SourceMediaUnit(profile, config, media, id, "private", title, ordinal, season,
            null, null, null, null, null, unavailable)
    }

    @Test fun filmEditionsStayTogetherAndNeverAutoplayEachOther() {
        val film = unit("Episode 1", kind = MediaKind.MOVIE)
        val cut = unit("Theatrical cut", 2, "2", MediaKind.MOVIE)
        val editions = listOf(film, cut)
        assertEquals("My film", moviePlayerTitle(film, "My film"))
        assertEquals("Theatrical cut", moviePlayerTitle(cut, "My film"))
        assertEquals("Editions", moviePlayerNavigation(film, null)?.picker)
        assertNull(moviePlayerNavigation(film, cut)?.upNext)
        assertEquals(mapOf(null to editions), moviePlayerGroups(editions, film))
        assertEquals(null to null, sourceVideoNeighbours(editions, film))
    }

    @Test fun actualSeasonPremiereAndSpecialNumbersReachThePlayer() {
        val end = unit("Finale", 2, "12")
        val premiere = unit("A return", 3, "13.5")
        assertEquals("Season 3 · Episode 13.5 · A return", moviePlayerNavigation(end, premiere)?.upNext)
        assertEquals("Specials · Episode 1", moviePlayerTitle(unit("Episode 1", 0)))
        assertEquals("Making of", moviePlayerTitle(unit("Making of", null, null)))
        assertEquals("Unassigned", moviePlayerSeason(null))
    }

    @Test fun seasonGroupsKeepSourceOrderAndRejectOtherScopes() {
        val first = unit("First")
        val extra = unit("Extra", null, null)
        val other = unit("Second", 2)
        val units = listOf(first, unit("Foreign", profile = "second"), other, extra,
            unit("Changed", config = "b".repeat(64)), unit("Movie", kind = MediaKind.MOVIE))
        val groups = moviePlayerGroups(units, first)
        assertEquals(listOf(1L, 2L, null), groups.keys.toList())
        assertEquals(listOf(first, other, extra), groups.values.flatten())
    }

    @Test fun nextAndPreviousStopAtAnUnavailableEpisodeWithoutSkippingIt() {
        val first = unit("First")
        val blocked = unit("Second", ordinal = "2", unavailable = "Soon")
        val third = unit("Third", ordinal = "3")
        val rows = listOf(first, blocked, third)
        assertNull(sourceVideoNeighbours(rows, first).second)
        assertNull(sourceVideoNeighbours(rows, third).first)
        assertEquals(rows, moviePlayerGroups(rows, first)[1L])
    }

    @Test fun animeRetainsTheSharedControlsAndItsOwnEpisodeTitle() {
        val anime = unit("Home", kind = MediaKind.ANIME)
        assertFalse(anime.isMovieOrTv)
        assertNull(moviePlayerNavigation(anime, anime))
        assertEquals("Home", moviePlayerTitle(anime))
    }

    private fun source(
        audio: SourceVideoAudio,
        quality: String = "1080p",
        container: SourceVideoContainer = SourceVideoContainer.HLS,
    ) = SourceVideoSource(
        "https://stream.example/private", quality, "Mirror", container,
        Headers.Builder().add("Authorization", "private").build(), audio, "en",
        listOf(SourceVideoSubtitle("https://subs.example/private", "en", null, null, "vtt", true)), null, null,
    )

    @Test fun audioSwitchHonoursQualityAndExcludesUnsupportedMirrors() {
        val variants = listOf(source(SourceVideoAudio.SUB), source(SourceVideoAudio.DUB),
            source(SourceVideoAudio.DUB, "720p", SourceVideoContainer.UNKNOWN), source(SourceVideoAudio.DUB, "480p"))
        val audio = requireNotNull(moviePlayerAudio(variants, 0, DefaultQuality.P720))
        assertEquals(Category.SUB, audio.switch.selected.category)
        assertEquals(Category.DUB, audio.switch.other?.category)
        assertEquals(3, audio.otherIndex)
        assertEquals(0, moviePlayerAudio(variants, 3, DefaultQuality.P720)?.otherIndex)
    }

    @Test fun missingAudioOrAnUnplayableAlternativeDoesNotAdvertiseASwitch() {
        val raw = source(SourceVideoAudio.RAW)
        val sub = source(SourceVideoAudio.SUB)
        val blocked = source(SourceVideoAudio.DUB, container = SourceVideoContainer.TORRENT)
        assertNull(moviePlayerAudio(listOf(raw, sub), 0, DefaultQuality.AUTO))
        assertNull(moviePlayerAudio(listOf(sub, blocked), 0, DefaultQuality.AUTO))
        assertNull(moviePlayerAudio(listOf(sub), 0, DefaultQuality.AUTO))
    }

    @Test fun sourcePickerShowsDeclaredMetadataOnly() {
        val text = moviePlayerSourceDetail(source(SourceVideoAudio.UNKNOWN))
        assertEquals("1080p · HLS · en · 1 subtitle track", text)
        assertFalse(text.contains("private"))
    }

    @Test fun subtitleFiltersUseSeasonAndEpisodeOnlyForNumberedSeries() {
        val film = moviePlayerNavigation(unit("Film", 1, "1", MediaKind.MOVIE), null)
        assertEquals("" to "", openSubtitlesDefaults("1", film))
        val series = moviePlayerNavigation(unit("Series", 3, "8.0"), null)
        assertEquals("3" to "8", openSubtitlesDefaults("8.0", series))
        assertEquals("3" to "", openSubtitlesDefaults("8.5", series))
        assertEquals("" to "3", openSubtitlesDefaults("3", null))
        for (season in listOf(null, 0L, 1_000L)) {
            val extra = moviePlayerNavigation(unit("Extra", season, null), null)
            assertEquals("" to "", openSubtitlesDefaults("", extra))
        }
    }

    @Test fun privateMovieAndSeriesSessionsDisableAutomaticSubtitleSearch() {
        for (kind in listOf(MediaKind.MOVIE, MediaKind.TV)) {
            val current = unit("Current", kind = kind)
            assertTrue(requireNotNull(moviePlayerNavigation(current, null, privateSession = true)).privateSession)
            assertFalse(requireNotNull(moviePlayerNavigation(current, null)).privateSession)
        }
    }

    @Test fun inPlayerListRequiresTheExactTitleSourceProfileAndConfiguration() {
        val current = unit("Current")
        val config = requireNotNull(current.configurationSha256)
        val installation = InstalledExtensionSource("owner", "https://repo.example", "source", "Source",
            "1", 1L, "b".repeat(64), 1L, true, null)
        val authority = SourceResourceAuthority(installation, current.profileId, "c".repeat(64), config)
        val item = SourceMediaItem(current.profileId, config, current.media, "private", "Show", null,
            null, null, emptyList(), null, false, null, null, null, null, null, emptyList())
        assertSame(item, moviePlayerLibraryItem(item, current, authority, current.profileId, false))
        assertNull(moviePlayerLibraryItem(item, current, authority, current.profileId, true))
        assertNull(moviePlayerLibraryItem(item, current, authority, "other", false))
        assertNull(moviePlayerLibraryItem(null, current, authority, current.profileId, false))
        assertNull(moviePlayerLibraryItem(item, unit("Other", kind = MediaKind.MOVIE), authority, current.profileId, false))
        assertNull(moviePlayerLibraryItem(item, unit("Other", config = "d".repeat(64)), authority, current.profileId, false))
        val retired = SourceResourceAuthority(installation.copy(active = false), current.profileId, authority.authoritySha256, config)
        assertNull(moviePlayerLibraryItem(item, current, retired, current.profileId, false))
    }
}

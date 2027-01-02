package com.anilili.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAnimeMatcherTest {
    private val matcher = LocalAnimeMatcher

    @Test fun desktopAndAndroidDownloadNamesKeepEpisodeButDropAudioQualityAndEpisodeTitle() {
        val desktop = "Show - E0012.50 - The Final Hour [Dub].mkv"
        assertEquals("12.5", matcher.episode(desktop))
        assertEquals("Show", matcher.titleFromFile(desktop))
        assertEquals("1", matcher.episode("Show - E1 [Sub].ts"))

        val device = "Episode 02 - Name [1080p].mp4"
        assertEquals("2", matcher.episode(device))
        assertNull(matcher.titleFromFile(device))
    }

    @Test fun looseReleasesKeepSeasonAndCanonicalEpisodeNumbers() {
        val release = "[Group] Spy.x.Family.S02E05v2.1080p.WEB-DL.mkv"
        assertEquals("5", matcher.episode(release))
        assertEquals("Spy x Family Season 2", matcher.titleFromFile(release))
        assertNull(matcher.titleFromFile("S02E03.webm"))
        assertEquals("3", matcher.episode("S02E03.webm"))
        assertEquals("5.5", matcher.episode("Show - 005.5v2 [720p] [ABCD1234].mkv"))
        assertEquals("1201", matcher.episode("One Piece - 1201.mp4"))
        assertEquals("1080", matcher.episode("One Piece E1080.mp4"))
        assertEquals("8", matcher.episode("08.mp4"))
        assertNull(matcher.titleFromFile("08.mp4"))
    }

    @Test fun technicalLabelsYearsAndSeasonNumbersAreNotEpisodes() {
        for (file in listOf("Show S02.mkv", "Show Season 2.mp4", "Show - 2020.mkv", "Show.1080p.mkv",
            "Show [HEVC 10bit] [720p].mkv", "Show 1920x1080.mp4", "Show (2022).mp4", "opening-theme.mkv")) {
            assertNull(file, matcher.episode(file))
        }
    }

    @Test fun aNumberedTitleDoesNotStealTheEpisodeOrSeasonNumber() {
        val file = "Mob Psycho 100 - 01.mkv"
        assertEquals("1", matcher.episode(file))
        assertEquals("Mob Psycho 100", matcher.titleFromFile(file))
        assertEquals("3", matcher.episode("Show Season 2 - 03.mp4"))
        assertEquals("4", matcher.episode("Show - 04 - Episode Title.mkv"))
        val label = "Show 2025 Season 2"
        assertEquals(label, matcher.query(label))
        val show = LocalAnimeCandidate(2, "Show 2nd Season", null, year = 2025)
        assertEquals(show, matcher.automatic(label, matcher.rank(label, listOf(show))))
    }

    @Test fun acceptsDesktopContainersAndRejectsPartialsAndOtherDocuments() {
        for (ext in listOf("MKV", "mp4", "M4V", "webm", "avi", "mov", "ts")) {
            assertTrue(matcher.isVideo("Show - E01.$ext"))
        }
        for (file in listOf(".hidden.mkv", "Show.part.mkv", "E04.tmp.mp4", "Show.mp4.part", "E02.srt", "E12.exe")) {
            assertFalse(file, matcher.isVideo(file))
            assertNull(file, matcher.episode(file))
        }
    }

    @Test fun queriesUseDesktopSeasonAndReleaseConventions() {
        assertEquals("Spy x Family 2025 Season 3", matcher.query("Spy x Family Season 3 (2025) [1080p]"))
        assertEquals("Sousou no Frieren", matcher.query("[SubsPlease] Sousou no Frieren - 01 (1080p) [ABCD1234]"))
        assertEquals("Mob Psycho 100 Season 2", matcher.query("Mob Psycho 100 II"))
        assertEquals("86 Eighty-Six", matcher.query("86 Eighty-Six"))
        assertEquals("Bocchi the Rock! Season 2", matcher.query("Bocchi the Rock! 2nd Season"))
        assertEquals("", matcher.query("[1080p]"))
        assertEquals("", matcher.query("x".repeat(513)))
    }

    @Test fun aliasesAccentsAndNativeNamesCanIdentifyTheSameShow() {
        val show = LocalAnimeCandidate(1, "Sōsō no Frieren", null, listOf("Frieren: Beyond Journey’s End", "葬送のフリーレン"))
        val other = LocalAnimeCandidate(2, "Bleach", null)
        for (label in listOf("Frieren Beyond Journey's End", "葬送のフリーレン", "Soso no Frieren")) {
            val ranked = matcher.rank(label, listOf(other, show, show))
            assertEquals(listOf(show), ranked)
            assertEquals(show, matcher.automatic(label, ranked))
        }
    }

    @Test fun neverAutomaticallyPicksBetweenRemakesOrAcrossSeasonBoundaries() {
        val original = LocalAnimeCandidate(1, "Show", null, year = 2005)
        val remake = original.copy(id = 2, year = 2020)
        val sequel = original.copy(id = 3, title = "Show 2nd Season", aliases = listOf("Show"))
        val choices = listOf(sequel, remake, original)
        assertNull(matcher.automatic("Show", matcher.rank("Show", choices)))
        assertEquals(remake, matcher.automatic("Show (2020)", matcher.rank("Show (2020)", choices)))
        assertNull(matcher.automatic("Show (2020)", listOf(original)))
        assertEquals(sequel, matcher.automatic("Show S02", matcher.rank("Show S02", choices)))
        assertNull(matcher.automatic("Show", listOf(sequel)))
        assertNull(matcher.automatic("Show Season 3", choices))
    }
}

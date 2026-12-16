package com.anilili.data.settings

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaSourceRef
import com.anilili.data.model.IdentityProvenance
import org.junit.Assert.*
import org.junit.Test

class ContentModeTest {
    @Test fun optionalModesAreOffByDefaultAndAnimeIsAlwaysAvailable() {
        assertEquals(listOf(ContentMode.ANIME), ContentAvailability().modes)
        assertEquals(listOf(ContentMode.ANIME, ContentMode.MOVIE_TV), ContentAvailability(moviesAndTv = true).modes)
        assertEquals(listOf(ContentMode.ANIME, ContentMode.COMICS), ContentAvailability(comics = true).modes)
        assertEquals(ContentMode.entries, ContentAvailability(true, true).modes)
        for (movies in listOf(false, true)) for (comics in listOf(false, true)) {
            assertTrue(ContentAvailability(movies, comics).allows(ContentMode.ANIME))
        }
    }

    @Test fun disabledSelectionFallsBackToAnimeWhileEnabledFiltersAndTypedTitlesStayIntact() {
        val movie = ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV)
        val comic = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHWA)
        assertEquals(ContentSelection(), ContentAvailability().effective(movie))
        assertEquals(ContentSelection(), ContentAvailability().effective(comic))
        assertEquals(movie, ContentAvailability(moviesAndTv = true).effective(movie))
        assertEquals(comic, ContentAvailability(comics = true).effective(comic))
        val title = ref(MediaKind.MANGA, "MANHWA")
        assertTrue(comic.matches(title)); assertFalse(ContentAvailability().effective(comic).matches(title))
        assertEquals(MediaKind.MANGA, title.kind); assertEquals("MANHWA", title.format)
    }

    private fun ref(kind: MediaKind, format: String? = null): MediaRef {
        val source = MediaSourceRef("quickjs", "fixture", "fixture", "same", IdentityProvenance("fixture"))
        return MediaRef(kind, source.mediaKey(kind), emptyList(), format, source)
    }

    @Test fun defaultsAndUnknownValuesFallBackWithoutInventingKinds() {
        assertEquals(ContentSelection(), ContentSelection.fromStored(null, null))
        assertEquals(ContentSelection(), ContentSelection.fromStored("future_mode", "MANGA"))
        ContentMode.entries.forEach { mode -> assertEquals(mode, ContentSelection.fromStored(mode.storedValue, null).mode) }
        assertEquals(listOf(ContentMode.ANIME, ContentMode.MOVIE_TV, ContentMode.COMICS), ContentMode.entries)
        assertEquals(setOf(MediaKind.MANGA, MediaKind.COMIC), ContentMode.COMICS.kinds)
    }

    @Test fun filmAndSeriesFiltersPreserveTypedIdentityAndDontAffectOtherModes() {
        val film = ref(MediaKind.MOVIE); val series = ref(MediaKind.TV)
        assertTrue(ContentSelection(ContentMode.MOVIE_TV).matches(film))
        assertTrue(ContentSelection(ContentMode.MOVIE_TV).matches(series))
        assertFalse(ContentSelection(ContentMode.MOVIE_TV, MediaKind.MOVIE).matches(series))
        assertFalse(ContentSelection(ContentMode.MOVIE_TV, MediaKind.TV).matches(film))
        assertTrue(ContentSelection(ContentMode.COMICS, MediaKind.TV).matches(ref(MediaKind.MANGA)))
        assertFalse(ContentSelection(ContentMode.MOVIE_TV).matches(ref(MediaKind.ANIME)))
        try { ContentSelection(ContentMode.MOVIE_TV, MediaKind.MANGA); fail("Reading kind accepted as a streaming filter") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun comicsMixAllFormatsByDefaultAndOptionalFiltersRequireDeclaredClassification() {
        val unclassified = ref(MediaKind.MANGA)
        val manhwa = ref(MediaKind.MANGA, "manhwa")
        val webtoon = ref(MediaKind.MANGA, "WEBTOON")
        val manhua = ref(MediaKind.MANGA, "MANHUA")
        val comic = ref(MediaKind.COMIC)
        val all = ContentSelection(ContentMode.COMICS)
        assertTrue(listOf(unclassified, manhwa, manhua, webtoon, comic).all(all::matches))
        for (format in ComicFormat.entries) {
            val filtered = all.copy(comicFormat = format)
            assertTrue(filtered.matches(ref(MediaKind.MANGA, format.name)))
            assertFalse(filtered.matches(unclassified))
            assertFalse(filtered.matches(ref(MediaKind.NOVEL, format.name)))
        }
        assertTrue(all.copy(comicFormat = ComicFormat.MANHWA).matches(manhwa))
        assertFalse(all.copy(comicFormat = ComicFormat.MANHWA).matches(webtoon))
        assertTrue(all.copy(comicFormat = ComicFormat.COMIC).matches(comic))
        assertFalse(all.matches(ref(MediaKind.NOVEL)))
        assertEquals(MediaKind.MANGA, manhwa.kind)
    }

    @Test fun oldReadingPreferencesRestoreAsComicsAllAndNovelsFallBackWithoutReclassification() {
        for (legacy in listOf("manga", "manhwa", "comics_webtoon")) {
            assertEquals(ContentSelection(ContentMode.COMICS), ContentSelection.fromStored(legacy, "TV", "MANHWA"))
        }
        assertEquals(ContentSelection(), ContentSelection.fromStored("novel", "TV", "MANHWA"))
        assertEquals(ContentSelection(ContentMode.COMICS), ContentSelection.fromStored("comics", null, "future-format"))
        assertEquals(ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHUA), ContentSelection.fromStored("comics", null, "MANHUA"))
        val novel = ref(MediaKind.NOVEL)
        ContentMode.entries.forEach { assertFalse(it.matches(novel)) }
        assertEquals(MediaKind.NOVEL, novel.kind)
    }

    @Test fun animeFilmsAndSpecialsStayInAnimeAndKeepTheirCanonicalIdentity() {
        for (format in listOf("MOVIE", "OVA", "SPECIAL", "TV")) {
            val anime = ref(MediaKind.ANIME, format)
            assertTrue(ContentSelection(ContentMode.ANIME).matches(anime))
            assertFalse(ContentSelection(ContentMode.MOVIE_TV).matches(anime))
            assertFalse(ContentSelection(ContentMode.COMICS).matches(anime))
            assertEquals(MediaKind.ANIME, anime.kind)
        }
    }
}

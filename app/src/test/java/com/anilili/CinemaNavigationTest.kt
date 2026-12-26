package com.anilili

import com.anilili.data.settings.MenuLanguage
import com.anilili.data.settings.ContentMode
import com.anilili.ui.nav.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaNavigationTest {
    @Test
    fun genericSearchUsesTheSelectedFamilyButExplicitAnimeLinksKeepTheirDestination() {
        ContentMode.entries.forEach { mode ->
            assertEquals(mode != ContentMode.ANIME, usesSourceSearch(mode, -1, null, null))
            assertEquals(mode != ContentMode.ANIME, usesSourceSearch(mode, null, null, null))
            assertTrue(!usesSourceSearch(mode, 42, null, null))
            assertTrue(!usesSourceSearch(mode, -1, "Action", null))
            assertTrue(!usesSourceSearch(mode, -1, null, "Cowboy Bebop"))
        }
    }

    @Test
    fun readingAndMovieNavigationNameSourceSearchAndModeSpecificSchedule() {
        ContentMode.entries.filter { it != ContentMode.ANIME }.forEach { mode ->
            assertEquals("Search sources", Tab.SEARCH.navigationLabel(MenuLanguage.ENGLISH, false, mode))
            assertEquals(if (mode == ContentMode.MOVIE_TV) "Releases" else "Anime schedule",
                Tab.SCHEDULE.navigationLabel(MenuLanguage.ENGLISH, true, mode))
            assertEquals("Buscar en fuentes", Tab.SEARCH.navigationLabel(MenuLanguage.SPANISH, true, mode))
            assertEquals("My List", Tab.MORE.navigationLabel(MenuLanguage.ENGLISH, false, mode))
        }
    }
    @Test
    fun phoneLayoutsPutSourcesBetweenMyListAndProfile() {
        assertEquals(
            listOf(Routes.HOME, Routes.MORE, Routes.SOURCES, Routes.SETTINGS),
            phoneTabs.map(Tab::route),
        )
        assertEquals(phoneTabs, cinemaPhoneTabs)
        assertEquals(listOf("Home", "My List", "Sources", "Profile"), phoneTabs.map { it.navigationLabel(MenuLanguage.ENGLISH, cinema = false) })
    }

    @Test
    fun widerNavigationRetainsBrowseScheduleAndSourcesBeforeProfile() {
        assertEquals(
            listOf(Routes.HOME, Routes.MORE, Routes.SEARCH, Routes.SCHEDULE, Routes.SOURCES, Routes.SETTINGS),
            cinemaTabs.map(Tab::route),
        )
        assertEquals(
            listOf("Home", "My List", "Browse", "Schedule", "Sources", "Profile"),
            cinemaTabs.map { it.navigationLabel(MenuLanguage.ENGLISH, cinema = true) },
        )
        assertTrue(cinemaTabs.all { it.navigationLabel(MenuLanguage.ENGLISH, cinema = true).isNotBlank() })
    }
}

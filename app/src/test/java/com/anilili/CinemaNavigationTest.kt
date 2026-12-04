package com.anilili

import com.anilili.data.settings.MenuLanguage
import com.anilili.ui.nav.Routes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaNavigationTest {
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

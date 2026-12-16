package com.anilili.ui.sources

import com.anilili.data.settings.ContentMode
import com.anilili.data.settings.ContentSelection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContentModeMenuStateTest {
    @Test fun navigationWaitsForTheDurableWriteAndRepeatedPressesDoNotStartAnother() = runTest {
        val written = CompletableDeferred<Unit>()
        val requests = mutableListOf<ContentSelection>()
        var navigated = 0
        val state = ContentModeMenuState(this) { requests += it; written.await() }
        val movie = ContentSelection(ContentMode.MOVIE_TV)
        state.choose(movie) { navigated++ }
        state.choose(ContentSelection(ContentMode.COMICS)) { navigated++ }
        assertTrue(state.saving)
        runCurrent()
        assertEquals(listOf(movie), requests); assertEquals(0, navigated)
        written.complete(Unit); runCurrent()
        assertFalse(state.saving); assertNull(state.message); assertEquals(1, navigated)
    }

    @Test fun failureKeepsTheMenuAvailableAndDoesNotNavigateOrPreventRetry() = runTest {
        var fail = true; var navigated = 0
        val state = ContentModeMenuState(this) { if (fail) throw java.io.IOException("fixture") }
        val selection = ContentSelection(ContentMode.COMICS)
        state.choose(selection) { navigated++ }; runCurrent()
        assertFalse(state.saving); assertNotNull(state.message); assertEquals(0, navigated)
        fail = false
        state.choose(selection) { navigated++ }; runCurrent()
        assertFalse(state.saving); assertNull(state.message); assertEquals(1, navigated)
    }

    @Test fun leavingTheProfileOrMenuCancelsPendingNavigation() = runTest {
        val written = CompletableDeferred<Unit>(); var navigated = false
        val state = ContentModeMenuState(backgroundScope) { written.await() }
        state.choose(ContentSelection(ContentMode.COMICS)) { navigated = true }
        runCurrent(); backgroundScope.cancel(); runCurrent()
        written.complete(Unit); runCurrent()
        assertFalse(state.saving); assertNull(state.message); assertFalse(navigated)
    }
}

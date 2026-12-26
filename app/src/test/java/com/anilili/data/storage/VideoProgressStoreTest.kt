package com.anilili.data.storage

import android.app.Application
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class VideoProgressStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: VideoProgressStore
    private fun ref(kind: MediaKind = MediaKind.MOVIE, source: String = "source", id: String = "title"): MediaRef {
        val bound = MediaSourceRef("js", "repository", source, id, IdentityProvenance("fixture"))
        return MediaRef(kind, bound.mediaKey(kind), emptyList(), sourceRef = bound)
    }
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath("video-progress.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "video-progress.db"); store = VideoProgressStore(database)
        IncognitoMode.init(context); IncognitoMode.set(false)
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); context.deleteDatabase("video-progress.db") }

    @Test fun watchedControlsRespectEditionSourceProfileAndUnknownDuration() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val origin = store.captureProgressOrigin(account)
        store.save(account, ref(), "cut", 12_000, 90_000, false)
        store.save(account, ref(), "removed", 23_000, 80_000, false)
        store.markMovieWatched(account, ref(), "cut", true, origin)
        store.markMovieWatched(account, ref(), "special", true, origin)
        val available = setOf("cut", "special")
        val positions = store.moviePositions(account, ref(), available)
        assertEquals(mapOf("cut" to VideoPosition(90_000, 90_000, true),
            "special" to VideoPosition(0, 0, true)), positions)
        assertTrue(store.moviePositions(account, ref(MediaKind.TV), available).isEmpty())
        assertTrue(store.moviePositions(account, ref(source = "another"), available).isEmpty())
        assertTrue(store.moviePositions(database.accountScope("other"), ref(), available).isEmpty())
        store.markMovieWatched(account, ref(), "cut", false, origin)
        assertEquals(VideoPosition(0, 90_000, false), store.get(account, ref(), "cut"))
        store.save(account, ref(), "cut", 15_000, 90_000, false)
        assertEquals(VideoPosition(15_000, 90_000, false), store.get(account, ref(), "cut"))
    }

    @Test fun privateOrStaleActionsCannotOverwriteEpisodeProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val origin = store.captureProgressOrigin(account)
        val show = ref(MediaKind.TV)
        store.save(account, show, "pilot", 2_000, 40_000, false)
        IncognitoMode.set(true)
        assertTrue(runCatching { store.markMovieWatched(account, show, "pilot", true, origin) }.isFailure)
        IncognitoMode.set(false)
        database.transaction(account.profileId) { adoptPhysicalProgress(setOf(show.target)) }
        assertTrue(runCatching { store.markMovieWatched(account, show, "pilot", true, origin) }.isFailure)
        assertEquals(VideoPosition(2_000, 40_000, false), store.get(account, show, "pilot"))
    }

    @Test fun restartRetainsExactTypedPositionWithoutCrossingAnyIdentityBoundary() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        store.save(account, ref(), "movie", 12_345, 100_000, false)
        assertEquals(VideoPosition(12_345, 100_000, false), store.get(account, ref(), "movie"))
        assertNull(store.get(account, ref(), "other")); assertNull(store.get(account, ref(kind = MediaKind.TV), "movie"))
        assertNull(store.get(account, ref(source = "other"), "movie")); assertNull(store.get(account, ref(id = "other"), "movie"))
        assertNull(store.get(database.accountScope("other"), ref(), "movie"))
        database.close(); database = MediaDatabase(context, "video-progress.db"); store = VideoProgressStore(database)
        assertEquals(VideoPosition(12_345, 100_000, false), store.get(account, ref(), "movie"))
    }

    @Test fun completionUsesTheHousePreferenceAndUnknownDurationCannotInventCompletion() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        store.save(account, ref(), "movie", 79_999, 100_000, false, thresholdPercent = 80)
        assertFalse(store.get(account, ref(), "movie")!!.completed)
        store.save(account, ref(), "movie", 80_000, 100_000, false, thresholdPercent = 80)
        assertTrue(store.get(account, ref(), "movie")!!.completed)
        store.save(account, ref(), "movie", 1_000, 0, false)
        assertEquals(VideoPosition(1_000, 100_000, true), store.get(account, ref(), "movie"))
        store.save(account, ref(), "unknown", 100_000, 0, false)
        assertFalse(store.get(account, ref(), "unknown")!!.completed)
        store.save(account, ref(), "overshoot", 110_000, 100_000, false)
        assertEquals(VideoPosition(100_000, 100_000, true), store.get(account, ref(), "overshoot"))
    }

    @Test fun privateSessionsDoNotWriteAndBindingRetirementCannotWriteIntoTheNextAccount() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        store.save(account, ref(), "movie", 1, 100, true)
        assertNull(store.get(account, ref(), "movie"))
        IncognitoMode.set(true); store.save(account, ref(), "movie", 1, 100, false)
        assertNull(store.get(account, ref(), "movie")); IncognitoMode.set(false)
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        try { store.save(account, ref(), "movie", 1, 100, false); fail("Retired account saved progress") }
        catch (_: StaleAccountScopeException) { }
        val active = database.accountScope("profile")
        assertNull(store.get(active, ref(), "movie"))
        store.save(active, ref(), "movie", 10, 100, false)
        database.transaction("profile") {
            assertEquals(1, outbox().size)
            assertTrue(outbox().single().value!!.containsKey("positionMs"))
            assertFalse(outbox().single().value!!.toString().contains("https://"))
        }
    }

    @Test fun malformedMeasurementsAndReadingKindsCannotReachStorage() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        for ((position, duration) in listOf(-1L to 100L, 1L to -1L, Long.MAX_VALUE to 100L, 1L to Long.MAX_VALUE)) {
            try { store.save(account, ref(), "movie", position, duration, false); fail("Invalid platform measurement saved") }
            catch (_: IllegalArgumentException) { }
        }
        try { store.save(account, ref(kind = MediaKind.MANGA), "chapter", 1, 100, false); fail("Reading position treated as video") }
        catch (_: IllegalArgumentException) { }
        assertNull(store.get(account, ref(), "movie"))
    }
}

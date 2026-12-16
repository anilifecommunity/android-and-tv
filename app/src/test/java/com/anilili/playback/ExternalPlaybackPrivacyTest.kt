package com.anilili.playback

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.anilili.data.library.*
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

class ExternalCancellingActivity : ComponentActivity() {
    var cancelAfterDispatch: (() -> Unit)? = null
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        super.startActivityForResult(intent, requestCode, options)
        cancelAfterDispatch?.invoke()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExternalPlaybackPrivacyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    @Before fun open() = runBlocking<Unit> {
        ReflectionHelpers.setField(Profiles, "prefs", null)
        context.getSharedPreferences("anilili_profiles", 0).edit().clear().commit(); Profiles.init(context)
        IncognitoMode.init(context); runBlocking { IncognitoMode.set(false) }
        context.getSharedPreferences("miruro_library", 0).edit().clear().commit()
        context.getDatabasePath("external-privacy.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "external-privacy.db")
        val runtime = LegacyLibraryRuntime(database, { Profiles.storageProfileId }, LibraryStore::acceptCommitted)
        LibraryStore.init(context, runtime); runtime.initialize(LegacyMediaSnapshot(emptyMap()))
        context.getSharedPreferences("external_playback", 0).edit().clear().commit()
        ReflectionHelpers.setField(ExternalPlaybackReturns, "pendingResult", null)
        ReflectionHelpers.setField(ExternalPlaybackReturns, "privateReturn", null)
    }
    @After fun close() = runBlocking<Unit> {
        IncognitoMode.set(false); LibraryStore.init(context)
        database.close(); context.deleteDatabase("external-privacy.db")
        ReflectionHelpers.setField(Profiles, "prefs", null)
    }

    @Test fun aPrivateExternalSessionIsNeverPersistedOrRecordedEvenIfPrivacyIsLaterDisabled() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get()
        ExternalPlaybackReturns.register(activity)
        controller.start().resume()
        try {
            runBlocking { LibraryStore.upsertHistory(HistoryEntry(21, "Series", null, 1.0, null, "source", "sub")) }
            assertTrue(runBlocking { IncognitoMode.set(true) })
            assertEquals(ExternalLaunch.STARTED, runBlocking { ExternalPlaybackReturns.launch(Intent("fixture.external.player"),
                ExternalPlaybackSession(21, 1.0, 10000, origin = externalPlaybackOrigin(LibraryStore.captureWriteTicket()))) })
            val started = shadowOf(activity).nextStartedActivityForResult
            assertNotNull(started)
            assertNull(context.getSharedPreferences("external_playback", 0).getString("session", null))
            assertTrue(runBlocking { IncognitoMode.set(false) })
            assertTrue(activity.activityResultRegistry.dispatchResult(started.requestCode, Activity.RESULT_OK,
                Intent().putExtra("end_by", "playback_completion")))
            val entry = LibraryStore.historyFor(21)!!
            assertFalse(entry.isEpisodeWatched(1.0)); assertEquals(0L, entry.positionMs)
            assertNull(context.getSharedPreferences("external_playback", 0).getString("session", null))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun unresolvedHandoffBlocksReplacementAndDiscardIgnoresItsLateCallback() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get(); ExternalPlaybackReturns.register(activity); controller.start().resume()
        try {
            fun session(episode: Double) = ExternalPlaybackSession(21, episode, 10000,
                origin = externalPlaybackOrigin(LibraryStore.captureWriteTicket()))
            assertEquals(ExternalLaunch.STARTED, runBlocking { ExternalPlaybackReturns.launch(Intent("fixture.external.player"), session(1.0)) })
            val old = shadowOf(activity).nextStartedActivityForResult!!
            val store = context.getSharedPreferences("external_playback", 0)
            val original = store.getString("session", null)
            assertEquals(ExternalLaunch.BLOCKED, runBlocking { ExternalPlaybackReturns.launch(Intent("fixture.external.player"), session(2.0)) })
            assertEquals(original, store.getString("session", null)); assertNull(shadowOf(activity).nextStartedActivityForResult)
            val review = runBlocking { requireNotNull(ExternalPlaybackReturns.review()) }
            assertFalse(review.canApply); assertTrue(review.canDiscard)
            assertTrue(runBlocking { ExternalPlaybackReturns.discard(review) })
            assertEquals(ExternalLaunch.STARTED, runBlocking { ExternalPlaybackReturns.launch(Intent("fixture.external.player"), session(2.0)) })
            val replacement = store.getString("session", null)
            activity.activityResultRegistry.dispatchResult(old.requestCode, Activity.RESULT_OK, Intent().putExtra("end_by", "playback_completion"))
            assertEquals(replacement, store.getString("session", null)); assertNull(store.getString("result", null))
            assertNull(ReflectionHelpers.getField<Any?>(ExternalPlaybackReturns, "pendingResult"))
            assertTrue(runBlocking { ExternalPlaybackReturns.discard(requireNotNull(ExternalPlaybackReturns.review())) })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun malformedPreferenceIsDiscardOnlyAndAnOldReviewCannotClearAReplacement() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        ExternalPlaybackReturns.register(controller.get()); controller.start().resume()
        try {
            val store = context.getSharedPreferences("external_playback", 0)
            assertTrue(store.edit().putInt("result", 12).commit())
            val review = runBlocking { requireNotNull(ExternalPlaybackReturns.review()) }
            assertTrue(review.unreadable); assertFalse(review.canApply); assertTrue(review.canDiscard)
            assertTrue(store.edit().putInt("result", 13).commit())
            assertFalse(runBlocking { ExternalPlaybackReturns.discard(review) }); assertEquals(13, store.getInt("result", 0))
            assertTrue(runBlocking { ExternalPlaybackReturns.discard(requireNotNull(ExternalPlaybackReturns.review())) })
            assertFalse(store.contains("result"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun cancellationAfterAndroidDispatchKeepsTheOriginalReceiptAvailableForTheActualReturn() {
        val controller = Robolectric.buildActivity(ExternalCancellingActivity::class.java).create()
        val activity = controller.get(); ExternalPlaybackReturns.register(activity); controller.start().resume()
        try {
            runBlocking {
                val launch = async(start = CoroutineStart.LAZY) {
                    ExternalPlaybackReturns.launch(Intent("fixture.external.player"), ExternalPlaybackSession(21, 1.0, 100_000,
                        origin = externalPlaybackOrigin(LibraryStore.captureWriteTicket())))
                }
                activity.cancelAfterDispatch = { launch.cancel() }
                launch.start()
                try { launch.await(); fail("Caller cancellation was swallowed") } catch (_: CancellationException) {}
            }
            activity.cancelAfterDispatch = null
            assertNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertNotNull(context.getSharedPreferences("external_playback", 0).getString("session", null))
            val review = runBlocking { requireNotNull(ExternalPlaybackReturns.review()) }
            assertNull(review.pending); assertTrue(review.canDiscard)
            assertTrue(runBlocking { ExternalPlaybackReturns.discard(review) })
        } finally { activity.cancelAfterDispatch = null; controller.pause().stop().destroy() }
    }

    @Test fun aDestroyedTrackedOwnerCannotFallBackToAnUntrackedExternalLaunch() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        ExternalPlaybackReturns.register(controller.get()); controller.start().resume().pause().stop().destroy()
        val request = ExternalPlaybackRequest("https://stream.example/episode.mp4", "Fixture", "mp4", 0, emptyMap(), emptyList())
        val session = ExternalPlaybackSession(21, 1.0, 100_000, origin = externalPlaybackOrigin(LibraryStore.captureWriteTicket()))
        assertFalse(runBlocking { launchExternalPlayer(context, request, session = session) })
        assertNull(shadowOf(context).nextStartedActivity)
        assertNull(context.getSharedPreferences("external_playback", 0).getString("session", null))
    }
}

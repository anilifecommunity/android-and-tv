package com.anilili.playback

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.ComponentActivity
import com.anilili.data.library.*
import com.anilili.data.privacy.IncognitoMode
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExternalPlaybackPrivacyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Before fun open() {
        IncognitoMode.init(context); runBlocking { IncognitoMode.set(false) }
        context.getSharedPreferences("miruro_library", 0).edit().clear().commit(); LibraryStore.init(context)
        context.getSharedPreferences("external_playback", 0).edit().clear().commit()
    }
    @After fun close() { runBlocking { IncognitoMode.set(false) } }

    @Test fun aPrivateExternalSessionIsNeverPersistedOrRecordedEvenIfPrivacyIsLaterDisabled() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get()
        ExternalPlaybackReturns.register(activity)
        controller.start().resume()
        try {
            runBlocking { LibraryStore.upsertHistory(HistoryEntry(21, "Series", null, 1.0, null, "source", "sub")) }
            assertTrue(runBlocking { IncognitoMode.set(true) })
            assertTrue(ExternalPlaybackReturns.launch(Intent("fixture.external.player"), ExternalPlaybackSession(21, 1.0, 10000)))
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
}

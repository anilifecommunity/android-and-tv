package com.anilili.playback

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ExternalReturnReceiptTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val store get() = context.getSharedPreferences("external_playback", Context.MODE_PRIVATE)
    private val json = Json
    @Before fun open() {
        assertTrue(store.edit().clear().commit())
        ReflectionHelpers.setField(ExternalPlaybackReturns, "pendingResult", null)
        ReflectionHelpers.setField(ExternalPlaybackReturns, "privateReturn", null)
    }
    private fun session(profile: String?) = ExternalPlaybackSession(21, 2.5, 100_000,
        origin = profile?.let { ExternalPlaybackOrigin(it, null, null, 1) }, launchId = UUID.randomUUID().toString())
    private fun saved(value: ExternalPlaybackSession) = json.encodeToString(ExternalPlaybackSession.serializer(), value)
    private fun returned(value: ExternalPlaybackSession) = json.encodeToString(PendingExternalPlaybackResult.serializer(),
        PendingExternalPlaybackResult(value, 25_000, 100_000, false, value.launchId))

    @Test fun deletionRemovesOnlyTheDecodedOriginalOwnerAndKeepsAnotherProfilesResult() {
        val one = session("one"); val two = session("two")
        assertTrue(store.edit().putString("session", saved(one)).putString("result", returned(two)).commit())
        ExternalPlaybackReturns.removeProfile(context, "one")
        assertFalse(store.contains("session")); assertEquals(returned(two), store.getString("result", null))
        ExternalPlaybackReturns.removeProfile(context, "two")
        assertFalse(store.contains("result"))
    }

    @Test fun unknownOrMalformedHistoricalReceiptsAreNeverGuessedToBelongToADeletedProfile() {
        val legacy = saved(session(null))
        assertTrue(store.edit().putString("session", legacy).putInt("result", 42).commit())
        ExternalPlaybackReturns.removeProfile(context, "one")
        assertEquals(legacy, store.getString("session", null)); assertEquals(42, store.getInt("result", 0))
    }

    @Test fun failedDeletionCommitRestoresBothReceiptValuesForJournalRetry() {
        val value = session("one"); val before = saved(value); val result = returned(value)
        assertTrue(store.edit().putString("session", before).putString("result", result).commit())
        var failNext = true
        val wrapped = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val actual = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by actual {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = actual.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun remove(key: String): SharedPreferences.Editor { editor.remove(key); return this }
                            override fun commit(): Boolean {
                                if (failNext) { failNext = false; editor.apply(); return false }
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        try { ExternalPlaybackReturns.removeProfile(wrapped, "one"); fail("Failed cleanup was acknowledged") }
        catch (_: IOException) {}
        assertEquals(before, store.getString("session", null)); assertEquals(result, store.getString("result", null))
        ExternalPlaybackReturns.removeProfile(context, "one")
        assertFalse(store.contains("session")); assertFalse(store.contains("result"))
    }
}

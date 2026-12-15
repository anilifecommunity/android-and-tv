package com.anilili.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ProfileSettingsWritesTest {
    @Test fun aSetterIsRegisteredBeforeItsCoroutineStartsAndSwitchAwaitsTheActualSave() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<Int>()
        val writes = ProfileSettingsWrites(this) {}
        assertTrue(writes.enqueue { gate.await(); seen += 1 })
        assertTrue(writes.enqueue { seen += 2 })
        val switching = async { writes.quiesce() }
        yield()
        assertFalse(switching.isCompleted)
        assertFalse(writes.enqueue { fail("Edit admitted after switch fence") })
        gate.complete(Unit); switching.await()
        assertEquals(listOf(1, 2), seen)
        writes.resume()
        assertTrue(writes.enqueue { seen += 3 })
        writes.quiesce()
        assertEquals(listOf(1, 2, 3), seen)
    }

    @Test fun failedEditsStayAheadOfLaterEditsAndRetryCannotRestoreAnOlderValue() = runBlocking<Unit> {
        var diskFull = true
        var saved = 0
        val writes = ProfileSettingsWrites(this) {}
        assertTrue(writes.enqueue { if (diskFull) throw IOException("Full"); saved = 1 })
        yield()
        assertTrue(writes.enqueue { saved = 2 })
        try { writes.quiesce(); fail("Unsaved edits reported settled") } catch (_: IOException) {}
        assertEquals(0, saved)
        diskFull = false
        writes.quiesce()
        assertEquals(2, saved)
    }

    @Test fun pausedOrFullQueuesRejectWithoutSilentlyAcceptingAnotherEdit() = runBlocking<Unit> {
        val writes = ProfileSettingsWrites(this) {}
        repeat(256) { assertTrue(writes.enqueue {}) }
        assertFalse(writes.enqueue { fail("Overflow ran") })
        writes.quiesce()
        assertFalse(writes.enqueue { fail("Frozen write ran") })
    }

    private class MemoryStore : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test fun aStoppedActorCannotReplayFailedEditsIntoItsReplacement() = runBlocking<Unit> {
        var stored = "original"
        val writes = ProfileSettingsWrites(this) {}
        writes.enqueue { throw IOException("Stopped actor") }; yield()
        writes.enqueue { stored = "old profile" }; yield()
        writes.beginActor()
        writes.enqueue { stored = "new profile" }
        writes.quiesce()
        assertEquals("new profile", stored)
    }

    @Test fun theSameActorFencesDirectEditsAndCanResumeAfterAnAbortedRestart() = runBlocking<Unit> {
        val actor = MemoryStore()
        val store = ProfileSettingsDataStore(actor)
        val key = intPreferencesKey("quality")
        val gate = CompletableDeferred<Unit>()
        val edit = async { store.updateData { gate.await(); it.toMutablePreferences().apply { this[key] = 1080 } } }
        yield()
        val switching = async { store.quiesce { it.toMutablePreferences().apply { this[intPreferencesKey("barrier")] = 1 } } }
        yield(); assertFalse(switching.isCompleted)
        gate.complete(Unit); edit.await(); switching.await()
        assertEquals(1080, actor.data.value[key])
        try { store.edit { it[key] = 720 }; fail("Edit ran through restart fence") } catch (_: IllegalStateException) {}
        store.resume(); store.edit { it[key] = 720 }
        assertEquals(720, actor.data.value[key])
    }
}

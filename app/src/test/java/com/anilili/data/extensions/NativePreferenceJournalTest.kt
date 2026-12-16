package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.DataStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePreferenceJournalTest {
    private val application get() = RuntimeEnvironment.getApplication()
    private val packageKey = "a".repeat(64)
    private var profile = "viewer"
    private lateinit var owner: NativeSourcePreferences
    private val before = NativeBindingProof(0, null)
    private val after = NativeBindingProof(1, "b".repeat(64))
    @Before fun open() {
        application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        owner = NativeSourcePreferences(application) { profile }
        owner.open(profile, packageKey).use { it.getSharedPreferences("sdk", 0).edit().putString("token", "old-private-fixture").apply() }
    }
    private fun current(storage: NativeSourcePreferences = owner) = storage.open(profile, packageKey).use {
        it.getSharedPreferences("sdk", 0).getString("token", null)
    }
    private fun stage(storage: NativeSourcePreferences = owner) = storage.openStaged(profile, packageKey).also {
        it.getSharedPreferences("sdk", 0).edit().putString("token", "new-private-fixture").apply()
    }

    @Test fun sdkDiscoveryWritesRemainPrivateToStageAndClosingItPreservesWorkingSettings() = runBlocking<Unit> {
        val working = owner.open(profile, packageKey)
        var changed = 0
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> changed++ }
        working.getSharedPreferences("cs3_datastore", 0).registerOnSharedPreferenceChangeListener(listener)
        owner.openStaged(profile, packageKey).use { context ->
            CloudStreamApp.withPluginContext(context) { DataStore.setKey("login", "staged-private-fixture") }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(0, changed)
            assertTrue(context.getSharedPreferences("cs3_datastore", 0).contains("login"))
            owner.open(profile, packageKey).use { assertFalse(it.getSharedPreferences("cs3_datastore", 0).contains("login")) }
            assertEquals("old-private-fixture", current())
        }
        working.close()
        assertEquals("old-private-fixture", current())
        assertFalse(application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toString().contains("staged-private-fixture"))
    }

    @Test fun journalBlocksOtherContextsAndSelectsRollbackOrCommitFromDatabaseProof() {
        stage().use { context ->
            val token = owner.prepareCommit(context, before, after)
            assertTrue(runCatching { current() }.isFailure)
            assertTrue(runCatching { context.getSharedPreferences("sdk", 0).edit().putString("late", "write").commit() }.isFailure)
            token.apply(); token.settle(before)
            assertEquals("old-private-fixture", current())
            val retry = owner.prepareCommit(context, before, after)
            retry.apply(); retry.settle(after)
        }
        assertEquals("new-private-fixture", current()); assertEquals(0L, owner.configuration(profile, packageKey))
        assertEquals(0L, owner.configurationChanges.value)
    }

    @Test fun restartAfterPreparedOrAppliedWriteRecoversExactBeforeOrAfterReceipt() {
        for ((apply, proof) in listOf(false to before, true to before, true to after)) {
            application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
            open()
            val context = stage(); val token = owner.prepareCommit(context, before, after)
            if (apply) token.apply()
            owner.pause()
            val restarted = NativeSourcePreferences(application) { profile }
            assertTrue(runCatching { current(restarted) }.isFailure)
            assertTrue(restarted.recover(profile, packageKey, proof))
            assertEquals(if (proof == after) "new-private-fixture" else "old-private-fixture", current(restarted))
            assertFalse(restarted.recover(profile, packageKey, proof))
        }
    }

    @Test fun unknownReceiptOrAnotherProfilePreservesRecoveryInputAndDoesNotGuess() {
        val context = stage(); val token = owner.prepareCommit(context, before, after); token.apply(); owner.pause()
        val disk = application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toMap()
        val restarted = NativeSourcePreferences(application) { profile }
        assertTrue(runCatching { restarted.recover(profile, packageKey, NativeBindingProof(2, "c".repeat(64))) }.isFailure)
        assertEquals(disk, application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all)
        profile = "other"
        assertTrue(runCatching { restarted.recover("viewer", packageKey, after) }.isFailure)
        assertEquals(disk, application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all)
        profile = "viewer"; assertTrue(restarted.recover(profile, packageKey, after))
        assertEquals("new-private-fixture", current(restarted))
    }

    @Test fun changedWorkingCacheCannotBeOverwrittenAndUnexecutedStageCanRebase() {
        stage().use { context ->
            owner.open(profile, packageKey).use { it.getSharedPreferences("sdk", 0).edit().putString("token", "refreshed-private-fixture").apply() }
            assertTrue(runCatching { owner.prepareCommit(context, before, after) }.isFailure)
        }
        assertEquals("refreshed-private-fixture", current())
        owner.openStaged(profile, packageKey).use { context ->
            owner.open(profile, packageKey).use { it.getSharedPreferences("sdk", 0).edit().putString("token", "latest-private-fixture").apply() }
            context.rebaseStagedBeforeExecution()
            assertEquals("latest-private-fixture", context.getSharedPreferences("sdk", 0).getString("token", null))
            context.getSharedPreferences("sdk", 0).edit().putString("token", "new-private-fixture").apply()
            val commit = owner.prepareCommit(context, before, after); commit.apply(); commit.settle(after)
        }
        assertEquals("new-private-fixture", current())
    }

    @Test fun unknownPrivateStateIsRetainedInsteadOfOverwrittenByRecovery() {
        val context = stage(); val token = owner.prepareCommit(context, before, after); token.apply(); owner.pause()
        val binding = extensionSha256(extensionCanonical(JsonArray(listOf(profile, packageKey).map(::JsonPrimitive))))
        val slot = SecureTokenStore(application, "native_source_prefs_v1_$binding")
        val root = extensionJson(requireNotNull(slot.loadStrict()).toByteArray(), 256 * 1024)
        val changed = JsonObject(root + ("names" to buildJsonObject { put("sdk", buildJsonObject { put("token", buildJsonObject {
            put("type", "string"); put("value", "unexpected-private-fixture")
        }) }) }))
        slot.save(changed.toString())
        val input = application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toMap()
        val restarted = NativeSourcePreferences(application) { profile }
        assertTrue(runCatching { restarted.recover(profile, packageKey, after) }.isFailure)
        assertEquals(input, application.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all)
        assertTrue(runCatching { current(restarted) }.isFailure)
    }
}

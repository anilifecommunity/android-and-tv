package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.anilili.data.auth.SecureTokenStore
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.DataStore
import kotlinx.coroutines.runBlocking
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
class NativeSourcePreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var profile = "one"
    private val owner = "a".repeat(64)
    private lateinit var storage: NativeSourcePreferences
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        storage = NativeSourcePreferences(context) { profile }
    }

    @Test fun allSharedPreferenceTypesRoundTripEncryptedAndNamespaceScoped() {
        storage.open(profile, owner).use { source ->
            assertSame(source, source.applicationContext)
            val prefs = source.getSharedPreferences("source_42", 0)
            assertTrue(prefs.edit().putString("empty", "").putString("token", "private-fixture-value")
                .putInt("int", Int.MIN_VALUE).putLong("long", Long.MIN_VALUE).putFloat("float", -1.5f)
                .putBoolean("boolean", true).putStringSet("set", mutableSetOf("", "two")).commit())
            assertEquals("", prefs.getString("empty", null)); assertEquals(Int.MIN_VALUE, prefs.getInt("int", 0))
            assertEquals(Long.MIN_VALUE, prefs.getLong("long", 0)); assertEquals(-1.5f, prefs.getFloat("float", 0f), 0f)
            assertTrue(prefs.getBoolean("boolean", false)); assertEquals(setOf("", "two"), prefs.getStringSet("set", null))
            val copy = prefs.getStringSet("set", null)!!; copy.clear(); assertEquals(2, prefs.getStringSet("set", null)!!.size)
            assertFalse(source.getSharedPreferences("source_43", 0).contains("token"))
            assertTrue(runCatching { prefs.getBoolean("token", false) }.exceptionOrNull() is ClassCastException)
            assertEquals(7, prefs.all.size)
        }
        val persisted = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all
        assertTrue(persisted.keys.any { it.startsWith("native_source_prefs_v1_") })
        assertFalse(persisted.toString().contains("private-fixture-value")); assertFalse(persisted.toString().contains("source_42"))
        storage.open(profile, owner).use { assertEquals("private-fixture-value", it.getSharedPreferences("source_42", 0).getString("token", null)) }
        assertFalse(java.io.File(context.applicationInfo.dataDir, "shared_prefs/source_42.xml").exists())
    }

    @Test fun packageProfileAndPreferenceNamesCannotInheritAnotherOwnersValues() {
        val original = storage.open(profile, owner)
        original.getSharedPreferences("shared", 0).edit().putString("key", "one-value").apply()
        storage.open(profile, "b".repeat(64)).use { assertNull(it.getSharedPreferences("shared", 0).getString("key", null)) }
        profile = "two"
        assertTrue(runCatching { original.getSharedPreferences("shared", 0).getString("key", null) }.isFailure)
        storage.open(profile, owner).use { it.getSharedPreferences("shared", 0).edit().putString("key", "two-value").apply() }
        profile = "one"
        original.close()
        storage.open(profile, owner).use { assertEquals("one-value", it.getSharedPreferences("shared", 0).getString("key", null)) }
    }

    @Test fun runtimeCacheDoesNotRetireItselfButUserEditsRetireOlderContexts() {
        val runtime = storage.open(profile, owner)
        val cache = runtime.getSharedPreferences("sdk", 0)
        cache.edit().putString("token", "first").apply(); cache.edit().putString("token", "refreshed").apply()
        assertEquals(0L, storage.configuration(profile, owner)); assertEquals(0L, storage.configurationChanges.value)
        storage.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use { settings ->
            settings.getSharedPreferences("sdk", 0).edit().putString("server", "chosen").apply()
            assertEquals(1L, storage.configuration(profile, owner)); assertEquals(1L, storage.configurationChanges.value)
            settings.getSharedPreferences("sdk", 0).edit().putString("server", "chosen").apply()
            assertEquals(1L, storage.configuration(profile, owner))
        }
        assertTrue(runCatching { cache.edit().putString("server", "stale").apply() }.isFailure)
        runtime.close()
        storage.open(profile, owner).use {
            val current = it.getSharedPreferences("sdk", 0)
            assertEquals("chosen", current.getString("server", null)); assertEquals("refreshed", current.getString("token", null))
        }
    }

    @Test fun sdkGlobalAndInlinedDataStorePathsKeepTheEncryptedWrapper() = runBlocking<Unit> {
        storage.open(profile, owner).use { source ->
            CloudStreamApp.withPluginContext(source) {
                assertSame(source, CloudStreamApp.getContext())
                DataStore.setKey("private", "sdk-fixture")
                assertEquals("sdk-fixture", DataStore.getKey("private", String::class.java))
            }
        }
        assertFalse(context.getSharedPreferences("cs3_datastore", 0).contains("private"))
        storage.open(profile, owner).use { source ->
            CloudStreamApp.withPluginContext(source) { assertEquals("sdk-fixture", DataStore.getKey("private", String::class.java)) }
        }
    }

    @Test fun pauseRevokesExistingContextsAndEditorsAndFailedSwitchResumeCreatesNewLeases() {
        val source = storage.open(profile, owner); val prefs = source.getSharedPreferences("sdk", 0)
        prefs.edit().putString("key", "kept").apply()
        val pending = prefs.edit().putString("key", "late")
        storage.pause()
        assertTrue(runCatching { pending.commit() }.isFailure); assertTrue(runCatching { prefs.all }.isFailure)
        assertTrue(runCatching { storage.open(profile, owner) }.isFailure)
        storage.resume()
        assertTrue(runCatching { prefs.all }.isFailure)
        storage.open(profile, owner).use { assertEquals("kept", it.getSharedPreferences("sdk", 0).getString("key", null)) }
    }

    @Test fun oversizedEditsAndDamagedCiphertextPreserveTheirPreviousRecoveryInput() {
        storage.open(profile, owner).use { source ->
            val prefs = source.getSharedPreferences("sdk", 0); prefs.edit().putString("key", "before").apply()
            val edit = prefs.edit(); repeat(6) { edit.putString("large$it", "x".repeat(65536)) }
            assertTrue(runCatching { edit.commit() }.isFailure); assertEquals("before", prefs.getString("key", null))
            assertTrue(runCatching { prefs.edit().putString("surrogate", "\uD800") }.isFailure)
        }
        val auth = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0)
        val slot = auth.all.keys.single { it.startsWith("native_source_prefs_v1_") }
        auth.edit().putString(slot, "damaged-fixture").commit()
        assertTrue(runCatching { storage.open(profile, owner) }.isFailure)
        assertEquals("damaged-fixture", auth.getString(slot, null))
    }

    @Test fun failedEncryptedCommitDoesNotPublishMemoryOrConfigurationChange() {
        val base = context; val actual = base.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0)
        var refuse = false
        val preferences = object : SharedPreferences by actual {
            override fun edit(): SharedPreferences.Editor {
                val delegate = actual.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor { delegate.putString(key, value); return this }
                    override fun remove(key: String?): SharedPreferences.Editor { delegate.remove(key); return this }
                    override fun commit(): Boolean { delegate.commit(); return !refuse }
                }
            }
        }
        val wrapped = object : ContextWrapper(base) { override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences }
        val ownerStore = NativeSourcePreferences(wrapped) { profile }
        ownerStore.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use { source ->
            val prefs = source.getSharedPreferences("sdk", 0); assertTrue(prefs.edit().putString("key", "kept").commit())
            refuse = true
            assertFalse(prefs.edit().putString("key", "rejected").commit())
            assertEquals("kept", prefs.getString("key", null)); assertEquals(1L, ownerStore.configuration(profile, owner))
            assertEquals(1L, ownerStore.configurationChanges.value)
        }
    }

    @Test fun listenersObserveCurrentSiblingLeasesAndQueuedCallbacksAreRevokedOnClose() = runBlocking<Unit> {
        val first = storage.open(profile, owner); val second = storage.open(profile, owner)
        val writer = first.getSharedPreferences("sdk", 0); val observing = second.getSharedPreferences("sdk", 0)
        var observed = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            assertSame(observing, prefs); assertEquals("key", key); observed++
        }
        observing.registerOnSharedPreferenceChangeListener(listener)
        writer.edit().putString("key", "first").apply()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, observed)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { writer.edit().putString("key", "late").apply() }
        second.close()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, observed); assertEquals("late", writer.getString("key", null)); first.close()
    }
}

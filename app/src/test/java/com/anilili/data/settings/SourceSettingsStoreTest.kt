package com.anilili.data.settings

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import com.anilili.data.auth.SecureTokenStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceSettingsStoreTest {
    @Before @After fun resetProcessLifetimeSettingsWorkers() = runBlocking<Unit> {
        // Each method models a fresh process; the singleton's collectors otherwise outlive its test Application.
        val workers = ReflectionHelpers.getStaticField<CoroutineScope>(SettingsStore::class.java, "scope")
        withTimeout(5000) { workers.coroutineContext[Job]!!.children.toList().forEach { it.cancelAndJoin() } }
        ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(SettingsStore::class.java, "loaded").value = false
    }
    @Test fun concurrentEditorsAndStaleProfilesCannotOverwriteEncryptedConfiguration() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val origin = "https://editing-fixture.example/extensions/"
        val identity = "quickjs:fixture-source"
        val before = JsonObject(emptyMap())
        val first = buildJsonObject { put("token", "private-first") }
        val second = buildJsonObject { put("token", "private-second") }
        SettingsStore.setExtensionSourceConfiguration(origin, identity, before)
        val results = listOf(first, second).map { next -> async(Dispatchers.Default) {
            try { SettingsStore.setExtensionSourceConfiguration(origin, identity, next, before, "default"); true }
            catch (_: IllegalStateException) { false }
        } }.awaitAll()
        assertEquals(1, results.count { it })
        val accepted = if (results[0]) first else second
        assertEquals(accepted, SettingsStore.extensionSourceConfiguration(origin, identity))
        try {
            SettingsStore.setExtensionSourceConfiguration(origin, identity, before, accepted, "another-profile")
            fail("Stale profile settings accepted")
        } catch (_: IllegalStateException) { }
        assertEquals(accepted, SettingsStore.extensionSourceConfiguration(origin, identity))
    }

    @Test fun persistsChoicesAndProtectsSecrets() = runBlocking<Unit> {
        // shortcut: pre-26 DataStore needs POSIX rename replacement; Linux CI covers it until Windows supports it.
        assumeFalse("Windows renameTo cannot replace the existing pre-26 DataStore file",
            Build.VERSION.SDK_INT < 26 && File.separatorChar == '\\')
        val context = RuntimeEnvironment.getApplication()
        SettingsStore.init(context)
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val first = "1".repeat(64)
        val second = "2".repeat(64)
        val origin = "https://primary-fixture.example/extensions/"
        val mirror = "https://mirror-fixture.example/extensions/"
        val identity = "quickjs:fixture-source"
        assertTrue(SettingsStore.isExtensionSourceEnabled(first))
        SettingsStore.setExtensionSourceEnabled(first, false)
        SettingsStore.setExtensionSourcePriority(listOf(second, first))
        assertFalse("Disabled source was re-enabled after changing priority", SettingsStore.isExtensionSourceEnabled(first))
        assertTrue(SettingsStore.isExtensionSourceEnabled(second))
        val sourceSettings = buildJsonObject { put("apiKey", "private-source-config-fixture"); put("language", "en") }
        SettingsStore.setExtensionSourceConfiguration(origin, identity, sourceSettings)
        try {
            SettingsStore.setExtensionSourceConfiguration(origin, identity, buildJsonObject { put("apiKey", "x".repeat(32768)) })
            fail("Oversized configuration was stored")
        } catch (_: IllegalArgumentException) { }
        assertEquals(sourceSettings, SettingsStore.extensionSourceConfiguration(origin, identity))
        assertEquals(JsonObject(emptyMap()), SettingsStore.extensionSourceConfiguration(mirror, identity))
        val backup = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive(first), backup["extension_disabled_sources_v1"])
        assertEquals(JsonPrimitive("$second,$first"), backup["extension_source_priority_v1"])
        assertFalse(backup.toString().contains("private-source-config-fixture"))
        assertFalse(backup.keys.any { it.startsWith("extension_source_config_") })
        val auth = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertFalse(auth.getString(SettingsStore.extensionConfigurationSlot(origin, identity), "")!!.contains("private-source-config-fixture"))
        SettingsStore.setExtensionSourceEnabled(first, true)
        assertTrue(SettingsStore.isExtensionSourceEnabled(first))
        SettingsStore.restoreSettings(backup)
        assertFalse(SettingsStore.isExtensionSourceEnabled(first))
        assertEquals(sourceSettings, SettingsStore.extensionSourceConfiguration(origin, identity))
    }
}

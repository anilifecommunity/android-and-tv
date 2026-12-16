package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import com.anilili.data.auth.SecureTokenStore
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeSettingsPreferencesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @Volatile private var profile = "viewer"
    @Volatile private var allowed = true
    private val owner = "a".repeat(64)
    private lateinit var storage: NativeSourcePreferences
    private lateinit var local: NativeSourcePreferences.NativePreferenceContext
    private lateinit var endpoint: NativeSettingsPreferencesEndpoint
    private lateinit var remote: NativeSettingsPrivateContext
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        storage = NativeSourcePreferences(context) { profile }
        local = storage.open(profile, owner, NativePreferencePurpose.USER_SETTINGS)
        endpoint = NativeSettingsPreferencesEndpoint(local) { check(allowed) { "private proof fixture" } }
        remote = NativeSettingsPrivateContext(context, endpoint)
    }
    @After fun close() { remote.close(); endpoint.close(); storage.pause() }

    @Test fun remoteAllTypesUseOnlyOriginalEncryptedOwnerAndAdvanceItsConfiguration() {
        val prefs = remote.getSharedPreferences("plugin_settings", Context.MODE_PRIVATE)
        assertSame(remote, remote.applicationContext)
        assertTrue(prefs.edit().putString("empty", "").putString("token", "private-setting-fixture")
            .putInt("int", Int.MIN_VALUE).putLong("long", Long.MIN_VALUE).putFloat("float", -1.5f)
            .putBoolean("boolean", true).putStringSet("set", mutableSetOf("", "two")).commit())
        assertEquals("", prefs.getString("empty", null)); assertEquals(Int.MIN_VALUE, prefs.getInt("int", 0))
        assertEquals(Long.MIN_VALUE, prefs.getLong("long", 0)); assertEquals(-1.5f, prefs.getFloat("float", 0f), 0f)
        assertTrue(prefs.getBoolean("boolean", false)); assertEquals(setOf("", "two"), prefs.getStringSet("set", null))
        prefs.getStringSet("set", null)!!.clear(); assertEquals(2, prefs.getStringSet("set", null)!!.size)
        assertTrue(runCatching { prefs.getBoolean("token", false) }.exceptionOrNull() is ClassCastException)
        assertEquals(1L, storage.configuration(profile, owner))
        storage.open(profile, owner).use { copy -> assertEquals(prefs.all, copy.getSharedPreferences("plugin_settings", 0).all) }
        val encrypted = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all
        assertTrue(encrypted.keys.any { it.startsWith("native_source_prefs_v1_") })
        assertFalse(encrypted.toString().contains("private-setting-fixture"))
        assertTrue(context.getSharedPreferences("plugin_settings", 0).all.isEmpty())
        assertTrue(prefs.edit().remove("token").commit()); assertFalse(prefs.contains("token"))
        assertTrue(prefs.edit().clear().commit()); assertTrue(prefs.all.isEmpty())
    }

    @Test fun malformedOrOversizedEditIsAtomicAndErrorsNeverContainPrivateValues() {
        val prefs = remote.getSharedPreferences("settings", 0)
        prefs.edit().putString("retained", "old").commit()
        val bad = buildJsonObject {
            put("op", "edit"); put("name", "settings"); put("runtime", false); put("clear", true)
            put("changes", buildJsonObject {
                put("retained", NativePreferenceValues.encode("private-invalid-fixture"))
                put("invalid", buildJsonObject { put("type", "float"); put("value", "not-a-number") })
            })
        }
        val failure = runCatching { endpoint.request(bad) }.exceptionOrNull()
        assertTrue(failure is NativeSettingsUnavailable)
        assertFalse(failure.toString().contains("private-invalid-fixture")); assertNull(failure?.cause)
        assertEquals("old", prefs.getString("retained", null))
        val oversized = JsonObject(bad + ("ignored" to JsonPrimitive("x".repeat(256 * 1024))))
        assertTrue(runCatching { endpoint.request(oversized) }.isFailure)
        assertEquals("old", prefs.getString("retained", null))
        val quotedBoolean = JsonObject(bad + ("runtime" to JsonPrimitive("true")))
        assertTrue(runCatching { endpoint.request(quotedBoolean) }.isFailure)
        assertEquals(1L, storage.configuration(profile, owner))
    }

    @Test fun runtimeCookiesShareOwnerSessionAcrossProcessesWithoutChangingUserSettingsRevision() {
        val ownerSession = UUID.randomUUID().toString()
        val transport = object : NativeSettingsRpc {
            override fun request(value: JsonObject): JsonObject {
                val reply = endpoint.request(value)
                return if (value["op"] == JsonPrimitive("current")) JsonObject(reply + ("cookieSession" to JsonPrimitive(ownerSession))) else reply
            }
            override fun close() = Unit
        }
        val view = NativeSettingsPrivateContext(context, transport)
        try {
            assertEquals(ownerSession, view.cookieSession)
            val jar = NativeSourceCookies(view)
            val url = "https://source.example/video".toHttpUrl()
            jar.saveFromResponse(url, listOf(Cookie.Builder().name("session").value("private-cookie-fixture").domain("source.example").path("/").secure().build()))
            val original = NativeSourceCookies(local, session = ownerSession)
            assertEquals("private-cookie-fixture", original.loadForRequest(url).single().value)
            assertEquals(0L, storage.configuration(profile, owner))
            assertTrue(original.loadForRequest("https://another.example/video".toHttpUrl()).isEmpty())
        } finally { view.close() }
    }

    @Test fun revokedProofOrProfileRejectsRetainedPreferencesAndQueuedCallbacks() {
        val prefs = remote.getSharedPreferences("settings", 0)
        var notifications = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> notifications++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        runBlocking(Dispatchers.IO) { prefs.edit().putString("quality", "1080p").commit() }
        allowed = false
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, notifications)
        assertTrue(runCatching { prefs.getString("quality", null) }.exceptionOrNull() is NativeSettingsUnavailable)
        allowed = true; profile = "another-viewer"
        assertTrue(runCatching { prefs.edit().putString("token", "foreign").commit() }.isFailure)
        var closedResources = 0
        profile = "viewer"
        remote.onClose(Closeable { closedResources++ })
        endpoint.close(); remote.retire()
        assertEquals(1, closedResources)
        assertTrue(runCatching { prefs.all }.isFailure)
        assertEquals("NativeSettingsPrivateContext", remote.toString())
    }
}

package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class KotatsuSourceConfigTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var profile = "viewer"
    private val owner = "a".repeat(64)
    private lateinit var storage: NativeSourcePreferences
    @Before fun open() {
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        storage = NativeSourcePreferences(context) { profile }
    }

    @Test fun defaultsAndExactKeyTypesComeFromThePinnedParserWithoutWritingConfiguration() {
        storage.open(profile, owner).use { lease ->
            val config = KotatsuSourceConfig(lease, "ORIGINAL")
            assertEquals("first.example", config[ConfigKey.Domain("first.example", "second.example")])
            assertEquals("Fixture UA", config[ConfigKey.UserAgent("Fixture UA")])
            assertTrue(config[ConfigKey.ShowSuspiciousContent(true)])
            assertFalse(config[ConfigKey.SplitByTranslations(false)])
            assertFalse(config[ConfigKey.DisableUpdateChecking()])
            assertFalse(config[ConfigKey.InterceptCloudflare()])
            assertNull(config[ConfigKey.PreferredImageServer(mapOf(null to "Default"), null)])
            assertEquals(0L, storage.configuration(profile, owner))
            assertTrue(lease.runtimePreferences(KotatsuSourceConfig.namespace("ORIGINAL")).all.isEmpty())
        }
    }

    @Test fun userWritesRetireTheOriginalContextAndStaySourceProfileAndOwnerScoped() {
        val lease = storage.open(profile, owner)
        val config = KotatsuSourceConfig(lease, "ORIGINAL")
        storage.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use { editor ->
            assertTrue(editor.getSharedPreferences(KotatsuSourceConfig.namespace("ORIGINAL"), 0).edit()
                .putString("domain", "custom-private.example").putBoolean("split_translations", true).commit())
        }
        assertTrue(runCatching { config[ConfigKey.Domain("first.example")] }.isFailure)
        lease.close()
        storage.open(profile, owner).use { current ->
            assertEquals("custom-private.example", KotatsuSourceConfig(current, "ORIGINAL")[ConfigKey.Domain("first.example")])
            assertTrue(KotatsuSourceConfig(current, "ORIGINAL")[ConfigKey.SplitByTranslations(false)])
            assertEquals("first.example", KotatsuSourceConfig(current, "ANOTHER")[ConfigKey.Domain("first.example")])
        }
        storage.open(profile, "b".repeat(64)).use { other ->
            assertEquals("first.example", KotatsuSourceConfig(other, "ORIGINAL")[ConfigKey.Domain("first.example")])
        }
        profile = "another-profile"
        storage.open(profile, owner).use { other ->
            assertEquals("first.example", KotatsuSourceConfig(other, "ORIGINAL")[ConfigKey.Domain("first.example")])
            val afterClose = KotatsuSourceConfig(other, "ORIGINAL")
            other.close()
            assertTrue(runCatching { afterClose[ConfigKey.UserAgent("UA")] }.isFailure)
        }
        val raw = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).all.toString()
        assertFalse(raw.contains("custom-private.example")); assertFalse(raw.contains("ORIGINAL"))
    }

    @Test fun corruptTypesAndHeaderTextAreRejectedWithoutFallbackOrSilentReclassification() {
        storage.open(profile, owner).use { lease ->
            val config = KotatsuSourceConfig(lease, "ORIGINAL")
            val preferences = lease.runtimePreferences(KotatsuSourceConfig.namespace("ORIGINAL"))
            assertTrue(preferences.edit().putString("split_translations", "true").putString("user_agent", "bad\r\nInjected").commit())
            assertTrue(runCatching { config[ConfigKey.SplitByTranslations(false)] }.exceptionOrNull() is ClassCastException)
            assertTrue(runCatching { config[ConfigKey.UserAgent("UA")] }.isFailure)
        }
    }
}

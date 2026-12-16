package com.anilili.data.auth

import android.content.Context
import android.app.Application
import com.anilili.data.settings.SettingsStore
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SecureSourceConfigurationTest {
    @Test fun configurationIsEncryptedAndOriginBoundWithoutChangingLegacyAccountData() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().putString(SecureTokenStore.KEY_TOKEN_LEGACY, "legacy-account-fixture").commit()
        val primarySlot = SettingsStore.extensionConfigurationSlot("https://primary-fixture.example/extensions/", "quickjs:sample")
        val mirrorSlot = SettingsStore.extensionConfigurationSlot("https://mirror-fixture.example/extensions/", "quickjs:sample")
        val otherSlot = SettingsStore.extensionConfigurationSlot("https://primary-fixture.example/extensions/", "quickjs:other")
        assertNotEquals(primarySlot, mirrorSlot)
        assertNotEquals(primarySlot, otherSlot)
        val first = SecureTokenStore(context, primarySlot)
        first.save("{\"apiKey\":\"source-only-fixture\"}")
        assertEquals("legacy-account-fixture", prefs.getString(SecureTokenStore.KEY_TOKEN_LEGACY, null))
        val encoded = prefs.getString(primarySlot, null)!!
        assertFalse(encoded.contains("source-only-fixture"))
        assertEquals("{\"apiKey\":\"source-only-fixture\"}", SecureTokenStore(context, primarySlot).load())
        assertNull(SecureTokenStore(context, mirrorSlot).load())
        prefs.edit().putString(mirrorSlot, encoded).commit()
        assertNull(SecureTokenStore(context, mirrorSlot).load())
        assertNotNull(first.load())
        first.clear()
        assertNull(first.load())
        assertEquals("legacy-account-fixture", prefs.getString(SecureTokenStore.KEY_TOKEN_LEGACY, null))
    }

    @Test fun concurrentSourceConfigurationWritesRetainOneWorkingKey() = runBlocking<Unit>(Dispatchers.Default) {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val start = CompletableDeferred<Unit>()
        val writes = (0 until 16).map { index -> async {
            start.await()
            SecureTokenStore(context, "source-test-$index").save("source-fixture-$index")
        } }
        start.complete(Unit)
        writes.awaitAll()
        for (index in 0 until 16) assertEquals("source-fixture-$index", SecureTokenStore(context, "source-test-$index").load())
    }
}

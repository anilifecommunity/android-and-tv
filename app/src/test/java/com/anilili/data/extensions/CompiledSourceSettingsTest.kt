package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CompiledSourceSettingsTest {
    private var profile = "viewer"
    private lateinit var preferences: NativeSourcePreferences
    private val ownerKey = "a".repeat(64)
    private val sourceName = "FIXTURE"
    private val released = AtomicInteger()
    private val domain = ConfigKey.Domain("books.example", "mirror.example")
    private val imageServer = ConfigKey.PreferredImageServer(mapOf(null to "Default", "images.example" to "Images"), null)
    private val keys = listOf(domain, imageServer, ConfigKey.UserAgent("Fixture UA"), ConfigKey.ShowSuspiciousContent(false),
        ConfigKey.SplitByTranslations(true), ConfigKey.DisableUpdateChecking(), ConfigKey.InterceptCloudflare())
    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        preferences = NativeSourcePreferences(context) { profile }
    }
    @After fun close() { preferences.pause() }
    private fun visit(transaction: suspend (suspend () -> Unit) -> Unit = { it() }): CompiledSourceSettingsVisit {
        val owner = preferences.open(profile, ownerKey, NativePreferencePurpose.USER_SETTINGS)
        return try { CompiledSourceSettingsVisit(owner, sourceName, keys, { preferences.requireActiveProfile("viewer") }, transaction,
            { released.incrementAndGet(); Unit }) }
        catch (failure: Throwable) { owner.close(); throw failure }
    }
    private fun read() = preferences.open(profile, ownerKey).use { owner ->
        val config = KotatsuSourceConfig(owner, sourceName)
        listOf(config.get(domain), config.get(imageServer), config.get(ConfigKey.UserAgent("Fixture UA")),
            config.get(ConfigKey.ShowSuspiciousContent(false)))
    }

    @Test fun allSealedKeysUseDefaultsAndOneAtomicRevisionThenResetOnlyDisplayedOverrides() = runBlocking<Unit> {
        preferences.open(profile, ownerKey).use {
            check(it.runtimePreferences(KotatsuSourceConfig.namespace(sourceName)).edit().putString("private-cache", "keep").commit())
        }
        val form = visit()
        try {
            assertEquals(7, form.schema.fields.size); assertEquals(0, form.values.size)
            assertEquals(listOf("books.example", null, "Fixture UA", false), read())
            form.save(buildJsonObject { put("domain", "mirror.example"); put("img_server", "images.example")
                put("user_agent", "Edited UA"); put("show_suspicious", true) })
            assertEquals(1L, preferences.configuration(profile, ownerKey))
            assertEquals(listOf("mirror.example", "images.example", "Edited UA", true), read())
        } finally { form.closeAndJoin() }
        val reset = visit()
        try { reset.save(reset.schema.reset(reset.values)) } finally { reset.closeAndJoin() }
        assertEquals(2L, preferences.configuration(profile, ownerKey))
        assertEquals(listOf("books.example", null, "Fixture UA", false), read())
        preferences.open(profile, ownerKey).use {
            assertEquals("keep", it.runtimePreferences(KotatsuSourceConfig.namespace(sourceName)).getString("private-cache", null))
        }
        assertEquals(2, released.get())
    }

    @Test fun invalidWholeBatchesAndFailedAdmissionNeverWritePartialSettings() = runBlocking<Unit> {
        val form = visit()
        try {
            for (edited in listOf(buildJsonObject { put("domain", "mirror.example"); put("show_suspicious", "true") },
                buildJsonObject { put("domain", "mirror.example"); put("unknown", true) },
                buildJsonObject { put("user_agent", "bad\r\nheader") }, buildJsonObject { put("domain", " ") })) {
                assertTrue(runCatching { form.save(edited) }.isFailure)
                assertEquals(0L, preferences.configuration(profile, ownerKey))
                assertEquals("books.example", read()[0])
            }
        } finally { form.closeAndJoin() }
        val rejected = visit { error("Installation changed before its settings transaction") }
        try { assertTrue(runCatching { rejected.save(buildJsonObject { put("domain", "mirror.example") }) }.isFailure) }
        finally { rejected.closeAndJoin() }
        assertEquals(0L, preferences.configuration(profile, ownerKey))
    }

    @Test fun concurrentConfigurationProfileRevokeAndClosedFormsRejectOldWriters() = runBlocking<Unit> {
        val first = visit(); val old = visit()
        try {
            first.save(buildJsonObject { put("domain", "mirror.example") })
            assertTrue(runCatching { old.save(buildJsonObject { put("domain", "other.example") }) }.isFailure)
            assertEquals("mirror.example", read()[0])
        } finally { first.closeAndJoin(); old.closeAndJoin() }
        val abandoned = visit()
        preferences.pause(); profile = "other"
        assertTrue(runCatching { abandoned.save(JsonObject(emptyMap())) }.isFailure)
        abandoned.closeAndJoin(); abandoned.closeAndJoin()
        assertTrue(runCatching { abandoned.save(JsonObject(emptyMap())) }.isFailure)
        assertEquals(3, released.get())
    }
}

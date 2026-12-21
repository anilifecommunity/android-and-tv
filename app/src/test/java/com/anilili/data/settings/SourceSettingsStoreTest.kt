package com.anilili.data.settings

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import java.io.File
import okio.buffer
import okio.sink
import com.anilili.data.auth.SecureTokenStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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

    @Test fun compiledSettingsHoldOriginalInstallChoiceThroughTheActualPrivateWrite() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        val owner = "d".repeat(64)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val save = async { SettingsStore.withCompiledSourceInstalled(owner, 1, profile) {
            entered.complete(Unit); release.await(); "saved"
        } }
        withTimeout(5000) { entered.await() }
        val removal = async { SettingsStore.setCompiledSourceInstalled(owner, false, 1, profile) }
        try { yield(); assertFalse(removal.isCompleted) } finally { release.complete(Unit) }
        assertEquals("saved", withTimeout(5000) { save.await() })
        withTimeout(5000) { removal.await() }
        var writes = 0
        assertTrue(runCatching { SettingsStore.withCompiledSourceInstalled(owner, 1, profile) { writes++ } }.isFailure)
        SettingsStore.setCompiledSourceInstalled(owner, true, 2, profile)
        assertTrue(runCatching { SettingsStore.withCompiledSourceInstalled(owner, 1, profile) { writes++ } }.isFailure)
        assertTrue(runCatching { SettingsStore.withCompiledSourceInstalled(owner, 3, "retired-$profile") { writes++ } }.isFailure)
        assertEquals(0, writes)
        assertEquals(3L, SettingsStore.withCompiledSourceInstalled(owner, 3, profile) { 3L })
    }

    @Test fun bundledSourceRemovalRestoreAndDisableRemainDurableIndependentAndRejectStaleWriters() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        val owner = "a".repeat(64)
        assertEquals(CompiledSourceChoice(), SettingsStore.compiledChoicesForProfile(profile).choice(owner))
        SettingsStore.setCompiledSourceInstalled(owner, false, 1, profile)
        val removed = SettingsStore.compiledChoicesForProfile(profile)
        withTimeout(5000) { SettingsStore.compiledSourceChoices.first { it == removed } }
        val backup = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive("$owner:0:2"), backup["compiled_source_choices_v1"])
        SettingsStore.setExtensionSourceEnabled(owner, false)
        SettingsStore.setCompiledSourceInstalled(owner, true, 2, profile)
        assertEquals(CompiledSourceChoice(true, 3), SettingsStore.compiledChoicesForProfile(profile).choice(owner))
        assertFalse(SettingsStore.isExtensionSourceEnabled(owner))
        assertTrue(runCatching { SettingsStore.setCompiledSourceInstalled(owner, false, 2, profile) }.isFailure)
        assertTrue(runCatching { SettingsStore.setCompiledSourceInstalled(owner, false, 3, "retired-$profile") }.isFailure)
        val original = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        val failing = object : DataStore<Preferences> by original {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw java.io.IOException("fixture")
        }
        ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", failing)
        try { assertTrue(runCatching { SettingsStore.setCompiledSourceInstalled(owner, false, 3, profile) }.isFailure) }
        finally { ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", original) }
        assertEquals(CompiledSourceChoice(true, 3), SettingsStore.compiledChoicesForProfile(profile).choice(owner))
        SettingsStore.restoreSettings(backup)
        assertEquals(CompiledSourceChoice(false, 2), SettingsStore.compiledChoicesForProfile(profile).choice(owner))
        assertTrue(runCatching { SettingsStore.restoreSettings(buildJsonObject { put("compiled_source_choices_v1", "corrupt") }) }.isFailure)
        assertEquals(CompiledSourceChoice(false, 2), SettingsStore.compiledChoicesForProfile(profile).choice(owner))
    }

    @Test fun homeCatalogueIsIndependentPerModeDurableRestorableAndRejectsStaleProfilesAndFailedWrites() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        val comics = "a".repeat(64); val video = "b".repeat(64)
        assertTrue(runCatching { SettingsStore.setSourceHomeChoice(ContentMode.COMICS, comics, profile) }.isFailure)
        SettingsStore.setContentModeEnabled(ContentMode.COMICS, true, profile)
        SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, true, profile)
        SettingsStore.setSourceHomeChoice(ContentMode.COMICS, comics, profile)
        SettingsStore.setSourceHomeChoice(ContentMode.MOVIE_TV, video, profile)
        val expected = mapOf(ContentMode.COMICS to comics, ContentMode.MOVIE_TV to video)
        withTimeout(5000) { SettingsStore.sourceHomeChoices.first { it == expected } }
        val backup = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive(encodeSourceHomeChoices(expected)), backup["source_home_choices_v1"])
        assertTrue(runCatching { SettingsStore.setSourceHomeChoice(ContentMode.COMICS, video, "retired-profile") }.isFailure)
        val original = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        val failing = object : DataStore<Preferences> by original {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw java.io.IOException("fixture")
        }
        ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", failing)
        try {
            assertTrue(runCatching { SettingsStore.setSourceHomeChoice(ContentMode.COMICS, video, profile) }.isFailure)
            assertEquals(expected, SettingsStore.sourceHomeChoices.value)
        } finally { ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", original) }
        SettingsStore.restoreSettings(buildJsonObject { put("source_home_choices_v1", "comics:$video") })
        withTimeout(5000) { SettingsStore.sourceHomeChoices.first { it == mapOf(ContentMode.COMICS to video) } }
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value)
    }

    @Test fun contentModeIsDurableBackedUpAndRejectsRetiredProfilesAndFailedWrites() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value)
        assertEquals(ContentAvailability(), SettingsStore.contentAvailability.value)
        val selection = ContentSelection(ContentMode.MOVIE_TV, com.anilili.data.model.MediaKind.TV)
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        assertTrue(runCatching { SettingsStore.setContentSelection(selection, profile) }.isFailure)
        SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, true, profile)
        SettingsStore.setContentSelection(selection, profile)
        val backup = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive("movie_tv"), backup["content_mode"])
        assertEquals(JsonPrimitive("TV"), backup["content_streaming_kind"])
        assertTrue(runCatching { SettingsStore.setContentSelection(ContentSelection(ContentMode.COMICS), "retired-$profile") }.isFailure)
        assertEquals(backup, SettingsStore.backupSettings())
        SettingsStore.restoreSettings(JsonObject(emptyMap()))
        withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection() } }
        SettingsStore.restoreSettings(backup)
        withTimeout(5000) { SettingsStore.contentSelection.first { it == selection } }
        val comics = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHWA)
        SettingsStore.setContentModeEnabled(ContentMode.COMICS, true, profile)
        SettingsStore.setContentSelection(comics, profile)
        val reading = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive("comics"), reading["content_mode"])
        assertEquals(JsonPrimitive("MANHWA"), reading["content_comic_format"])
        assertNull(reading["content_streaming_kind"])
        withTimeout(5000) { SettingsStore.contentSelection.first { it == comics } }
        val originalStore = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        val failing = object : DataStore<Preferences> by originalStore {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw java.io.IOException("fixture")
        }
        ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", failing)
        try {
            assertTrue(runCatching { SettingsStore.setContentSelection(ContentSelection(ContentMode.ANIME), profile) }.isFailure)
            assertEquals(comics, SettingsStore.contentSelection.value)
        } finally { ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", originalStore) }
        assertEquals(reading, SettingsStore.backupSettings())
        for (legacy in listOf("manga", "manhwa", "comics_webtoon")) {
            SettingsStore.restoreSettings(buildJsonObject {
                put("content_mode", legacy); put("content_streaming_kind", "TV"); put("content_comic_format", "MANHWA")
            })
            withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection() } }
            assertFalse(SettingsStore.backupSettings()["content_comics_enabled"] == JsonPrimitive(true))
            SettingsStore.restoreSettings(buildJsonObject {
                put("content_mode", legacy); put("content_streaming_kind", "TV"); put("content_comic_format", "MANHWA")
                put("content_comics_enabled", true)
            })
            withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection(ContentMode.COMICS) } }
        }
        SettingsStore.restoreSettings(reading)
        withTimeout(5000) { SettingsStore.contentSelection.first { it == comics } }
        SettingsStore.restoreSettings(buildJsonObject { put("content_mode", "novel") })
        withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection() } }
    }

    @Test fun optionalFamiliesAreIndependentAndDisablingTheActiveOneCommitsAnimeFallback() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, true, profile)
        SettingsStore.setContentModeEnabled(ContentMode.COMICS, true, profile)
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value)
        val comics = ContentSelection(ContentMode.COMICS, comicFormat = ComicFormat.MANHUA)
        SettingsStore.setContentSelection(comics, profile)
        withTimeout(5000) { SettingsStore.contentSelection.first { it == comics } }
        SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, false, profile)
        assertEquals("comics", SettingsStore.backupSettings()["content_mode"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("MANHUA"), SettingsStore.backupSettings()["content_comic_format"])
        SettingsStore.setContentModeEnabled(ContentMode.COMICS, false, profile)
        val off = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive("anime"), off["content_mode"])
        assertEquals(JsonPrimitive(false), off["content_movies_tv_enabled"])
        assertEquals(JsonPrimitive(false), off["content_comics_enabled"])
        assertNull(off["content_streaming_kind"]); assertNull(off["content_comic_format"])
        withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection() } }
        for (enabled in listOf(false, true)) assertTrue(runCatching { SettingsStore.setContentModeEnabled(ContentMode.ANIME, enabled, profile) }.isFailure)
        assertTrue(runCatching { SettingsStore.setContentModeEnabled(ContentMode.COMICS, true, "retired-$profile") }.isFailure)
        assertEquals(off, SettingsStore.backupSettings())
        SettingsStore.setContentModeEnabled(ContentMode.COMICS, true, profile)
        SettingsStore.setContentSelection(comics, profile)
        val saved = SettingsStore.backupSettings()
        SettingsStore.restoreSettings(JsonObject(emptyMap()))
        withTimeout(5000) { SettingsStore.contentAvailability.first { it == ContentAvailability() } }
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value)
        SettingsStore.restoreSettings(saved)
        withTimeout(5000) { SettingsStore.contentSelection.first { it == comics } }
        withTimeout(5000) { SettingsStore.contentAvailability.first { it == ContentAvailability(comics = true) } }
    }

    @Test fun failedOptOutDoesNotHideTheActiveModeOrPublishAnUnsavedSwitch() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        val profile = com.anilili.data.profiles.Profiles.activeId.value ?: "default"
        SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, true, profile)
        val movie = ContentSelection(ContentMode.MOVIE_TV, com.anilili.data.model.MediaKind.MOVIE)
        SettingsStore.setContentSelection(movie, profile)
        withTimeout(5000) { SettingsStore.contentSelection.first { it == movie } }
        val before = SettingsStore.backupSettings()
        val original = ReflectionHelpers.getStaticField<DataStore<Preferences>>(SettingsStore::class.java, "store")
        val failing = object : DataStore<Preferences> by original {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = throw java.io.IOException("fixture")
        }
        ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", failing)
        try {
            assertTrue(runCatching { SettingsStore.setContentModeEnabled(ContentMode.MOVIE_TV, false, profile) }.isFailure)
            assertEquals(movie, SettingsStore.contentSelection.value)
            assertTrue(SettingsStore.contentAvailability.value.moviesAndTv)
        } finally { ReflectionHelpers.setStaticField(SettingsStore::class.java, "store", original) }
        assertEquals(before, SettingsStore.backupSettings())
    }

    @Test fun malformedBackupOptInsCannotEnableOptionalFamilies() = runBlocking<Unit> {
        SettingsStore.init(RuntimeEnvironment.getApplication())
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        for (invalid in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull)) {
            SettingsStore.restoreSettings(buildJsonObject {
                put("content_mode", "comics")
                put("content_movies_tv_enabled", invalid); put("content_comics_enabled", invalid)
            })
            val backedUp = SettingsStore.backupSettings()
            assertNull(backedUp["content_movies_tv_enabled"]); assertNull(backedUp["content_comics_enabled"])
            assertEquals(JsonPrimitive("anime"), backedUp["content_mode"])
        }
        SettingsStore.restoreSettings(buildJsonObject {
            put("content_mode", "comics"); put("content_comics_enabled", true)
        })
        withTimeout(5000) { SettingsStore.contentSelection.first { it == ContentSelection(ContentMode.COMICS) } }
    }

    @Test fun existingProfileWithNoOptInsStartsInAnimeWithoutChangingOtherPreferences() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.filesDir, "datastore/anilili_settings.preferences_pb")
        file.parentFile!!.mkdirs()
        val prefs = androidx.datastore.preferences.core.mutablePreferencesOf(
            androidx.datastore.preferences.core.stringPreferencesKey("content_mode") to "comics",
            androidx.datastore.preferences.core.stringPreferencesKey("content_comic_format") to "MANHWA",
            androidx.datastore.preferences.core.booleanPreferencesKey("show_skip_button") to false,
        )
        file.outputStream().use { output ->
            val sink = output.sink().buffer()
            sink.use { androidx.datastore.preferences.core.PreferencesSerializer.writeTo(prefs, it) }
        }
        SettingsStore.init(context)
        withTimeout(5000) { SettingsStore.awaitLoaded() }
        assertEquals(ContentSelection(), SettingsStore.contentSelection.value)
        assertEquals(ContentAvailability(), SettingsStore.contentAvailability.value)
        val backup = SettingsStore.backupSettings()
        assertEquals(JsonPrimitive("anime"), backup["content_mode"])
        assertNull(backup["content_comic_format"])
        assertEquals(JsonPrimitive(false), backup["show_skip_button"])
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

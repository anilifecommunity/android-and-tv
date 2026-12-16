package com.anilili.data.reading

import android.app.Application
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReaderPreferencesTest {
    @Test fun storedTitleModesAcceptEverySupportedModeAndRejectUnknownImportValues() {
        fun record(mode: String) = LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject {
            put("key", "readerMode-" + "a".repeat(64)); put("value", mode)
        })
        for (mode in listOf("ltr", "rtl", "vertical_paged", "vertical", "webtoon")) assertEquals(mode, record(mode).value.getValue("value").jsonPrimitive.content)
        try { record("sideways"); fail("Unknown imported reader mode accepted") } catch (_: IllegalArgumentException) { }
    }
    @Test fun continuousModesKeepIndependentTitleOverridesAndWidthFittedNativeOptions() = runBlocking<Unit> {
        store.set("profile1", "readingMode", JsonPrimitive("vertical"))
        store.set("profile1", "readingMode", JsonPrimitive("webtoon"), ref())
        store.set("profile1", "cropBorders", JsonPrimitive(true))
        val state = store.load("profile1", ref())
        assertEquals("vertical", state.defaults.text("readingMode"))
        assertEquals("webtoon", state.effective.text("readingMode"))
        val native = state.effective.widthFitted()
        assertEquals("width", native.text("fitMode")); assertTrue(native.flag("cropBorders"))
        assertEquals("contain", state.effective.text("fitMode"))
        assertEquals("ltr", store.load("profile2").effective.text("readingMode"))
        assertTrue(ReaderPreferences().flag("autoWebtoon")); assertTrue(ReaderPreferences().flag("showPageNumber"))
        assertEquals(0.0, ReaderPreferences().number("webtoonPageGap"), 0.0)
        assertEquals(6.0, ReaderPreferences().number("preloadCount"), 0.0)
        store.set("profile1", "autoWebtoon", JsonPrimitive(false))
        store.set("profile1", "showPageNumber", JsonPrimitive(false))
        store.set("profile1", "webtoonPageGap", JsonPrimitive(12))
        store.set("profile1", "preloadCount", JsonPrimitive(3))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        val reopened = store.load("profile1").effective
        assertFalse(reopened.flag("autoWebtoon")); assertFalse(reopened.flag("showPageNumber"))
        assertEquals(12.0, reopened.number("webtoonPageGap"), 0.0)
        assertEquals(3.0, reopened.number("preloadCount"), 0.0)
        assertEquals(3, reopened.preloadCount(false)); assertEquals(1, reopened.preloadCount(true))
    }
    @Test fun borderCroppingIsOptInAndSurvivesProfileReopen() = runBlocking<Unit> {
        assertFalse(ReaderPreferences().flag("cropBorders"))
        store.set("profile1", "cropBorders", JsonPrimitive(true))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        assertTrue(store.load("profile1").effective.flag("cropBorders"))
        assertFalse(store.load("profile2").effective.flag("cropBorders"))
        store.set("profile1", "cropBorders", null)
        assertFalse(store.load("profile1").effective.flag("cropBorders"))
    }
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: ReaderPreferencesStore
    private fun ref(source: String = "source", kind: MediaKind = MediaKind.MANGA): MediaRef {
        val identity = MediaSourceRef("js", "repository", source, "title", IdentityProvenance("fixture"))
        return MediaRef(kind, identity.mediaKey(kind), emptyList(), sourceRef = identity)
    }
    @Before fun start() { context.deleteDatabase("reader-prefs.db"); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database) }
    @After fun stop() { database.close() }

    @Test fun pinnedDisplayAndComfortDefaultsAndLegacyBackgroundAreRetained() {
        val prefs = ReaderPreferences()
        assertEquals(16.0, prefs.number("fontSize"), 0.0); assertEquals(1.6, prefs.number("lineHeight"), 0.0)
        assertEquals(20.0, prefs.number("marginWidth"), 0.0); assertEquals(8.0, prefs.number("paragraphSpacing"), 0.0)
        assertEquals("inter", prefs.text("fontFamily")); assertEquals("dark", prefs.text("theme"))
        assertEquals("contain", prefs.text("fitMode")); assertEquals("black", prefs.text("mangaBackground")); assertEquals("none", prefs.text("colorFilter"))
        assertTrue(prefs.flag("keepScreenOn")); assertTrue(prefs.flag("fullscreen")); assertFalse(prefs.flag("textAlignJustify"))
        assertFalse(prefs.flag("volumeKeys")); assertFalse(prefs.flag("invertVolumeKeys"))
        assertEquals(3.0, prefs.number("autoScrollSpeed"), 0.0); assertTrue(prefs.flag("autoScrollButton"))
        assertFalse(prefs.flag("novelPaginated")); assertEquals("auto", prefs.text("novelTextDirection"))
        assertEquals(-1.0, prefs.number("brightness"), 0.0); assertEquals("system", prefs.text("orientation"))
        assertEquals("system", ReaderPreferences(buildJsonObject { put("background", "dark") }).text("mangaBackground"))
        assertEquals("white", ReaderPreferences(buildJsonObject { put("background", "dark"); put("mangaBackground", "white") }).text("mangaBackground"))
    }

    @Test fun profileDefaultsAndTypedTitleOverridesPersistAndResetIndependently() = runBlocking<Unit> {
        store.set("profile1", "fontSize", JsonPrimitive(20))
        store.set("profile1", "fitMode", JsonPrimitive("width"))
        assertEquals(20.0, store.load("profile1").effective.number("fontSize"), 0.0)
        assertEquals("width", store.load("profile1", ref()).effective.text("fitMode"))
        store.set("profile1", "fitMode", JsonPrimitive("height"), ref())
        assertEquals("height", store.load("profile1", ref()).effective.text("fitMode"))
        assertEquals("width", store.load("profile1", ref()).defaults.text("fitMode"))
        assertEquals("width", store.load("profile1", ref("other")).effective.text("fitMode"))
        assertEquals("width", store.load("profile1", ref(kind = MediaKind.COMIC)).effective.text("fitMode"))
        assertEquals("contain", store.load("profile2", ref()).effective.text("fitMode"))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        assertEquals("height", store.load("profile1", ref()).fitOverride)
        store.set("profile1", "fitMode", null, ref())
        assertNull(store.load("profile1", ref()).fitOverride)
        assertEquals("width", store.load("profile1", ref()).effective.text("fitMode"))
    }

    @Test fun volumeKeysStayOptInAndProfileLocalAfterReopening() = runBlocking<Unit> {
        store.set("profile1", "volumeKeys", JsonPrimitive(true))
        store.set("profile1", "invertVolumeKeys", JsonPrimitive(true))
        store.set("profile1", "autoScrollSpeed", JsonPrimitive(7))
        store.set("profile1", "autoScrollButton", JsonPrimitive(false))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        val enabled = store.load("profile1").effective
        assertTrue(enabled.flag("volumeKeys")); assertTrue(enabled.flag("invertVolumeKeys"))
        assertEquals(7.0, enabled.number("autoScrollSpeed"), 0.0); assertFalse(enabled.flag("autoScrollButton"))
        assertFalse(store.load("profile2").effective.flag("volumeKeys"))
    }

    @Test fun novelPagesAndTextDirectionPersistWithoutChangingMangaDirection() = runBlocking<Unit> {
        store.set("profile1", "novelPaginated", JsonPrimitive(true))
        store.set("profile1", "novelTextDirection", JsonPrimitive("rtl"))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        val enabled = store.load("profile1").effective
        assertTrue(enabled.flag("novelPaginated")); assertEquals("rtl", enabled.text("novelTextDirection"))
        assertEquals("ltr", enabled.text("readingMode"))
        assertFalse(store.load("profile2").effective.flag("novelPaginated"))
        try { store.set("profile1", "novelTextDirection", JsonPrimitive("sideways")); fail("Unknown direction accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun tapZonesPersistResetAndStayIndependentAcrossProfilesAndModes() = runBlocking<Unit> {
        val custom = ReaderTapLayout.default(false).withAction(0, ReaderTapAction.nextChapter)
        store.set("profile1", "tapZonesPaged", JsonPrimitive(custom.encode()))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        assertEquals(ReaderTapAction.nextChapter, store.load("profile1").effective.tapLayout(false).actionAt(.1, .1))
        assertEquals(ReaderTapAction.scrollUp, store.load("profile1").effective.tapLayout(true).actionAt(.1, .1))
        assertEquals(ReaderTapAction.prevPage, store.load("profile2").effective.tapLayout(false).actionAt(.1, .1))
        store.set("profile1", "tapZonesPaged", null)
        assertEquals(ReaderTapAction.prevPage, store.load("profile1").effective.tapLayout(false).actionAt(.1, .1))
        try { store.set("profile1", "tapZonesPaged", JsonPrimitive("x".repeat(8193))); fail("Unbounded layout accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun landscapeSpreadsAreOptInAndProfileLocalAfterReopening() = runBlocking<Unit> {
        assertFalse(store.load("profile1").effective.flag("doublePageLandscape"))
        store.set("profile1", "doublePageLandscape", JsonPrimitive(true))
        database.close(); database = MediaDatabase(context, "reader-prefs.db"); store = ReaderPreferencesStore(database)
        assertTrue(store.load("profile1").effective.flag("doublePageLandscape"))
        assertFalse(store.load("profile2").effective.flag("doublePageLandscape"))
    }

    @Test fun atomicEditsKeepOtherFieldsAndRejectInvalidOrSecretKeys() = runBlocking<Unit> {
        coroutineScope {
            awaitAll(async { store.set("profile1", "fontSize", JsonPrimitive(24)) }, async { store.set("profile1", "theme", JsonPrimitive("sepia")) })
        }
        assertEquals(24.0, store.load("profile1").effective.number("fontSize"), 0.0)
        assertEquals("sepia", store.load("profile1").effective.text("theme"))
        for ((key, value) in listOf("fontSize" to JsonPrimitive(Double.NaN), "fontSize" to JsonPrimitive(1000), "theme" to JsonPrimitive("future"),
            "fullscreen" to JsonPrimitive("true"), "providerToken" to JsonPrimitive("private"))) {
            try { store.set("profile1", key, value); fail("Invalid preference accepted") } catch (_: IllegalArgumentException) { }
        }
        database.transaction("profile1") { activateBinding(CloudBinding("account1", "remote1")) }
        assertEquals(24.0, store.load("profile1").effective.number("fontSize"), 0.0)
        database.transaction("profile1") { assertTrue(outbox().isEmpty()) }
    }

    @Test fun titleDirectionAndFitOverrideAndResetIndependently() = runBlocking<Unit> {
        store.set("profile1", "readingMode", JsonPrimitive("rtl"))
        store.set("profile1", "fitMode", JsonPrimitive("width"))
        store.set("profile1", "readingMode", JsonPrimitive("vertical_paged"), ref())
        assertNull(store.load("profile1", ref()).fitOverride)
        assertEquals("vertical_paged", store.load("profile1", ref()).effective.text("readingMode"))
        store.set("profile1", "fitMode", JsonPrimitive("height"), ref())
        assertEquals("vertical_paged", store.load("profile1", ref()).effective.text("readingMode"))
        assertEquals("rtl", store.load("profile1", ref("other")).effective.text("readingMode"))
        store.set("profile1", "readingMode", null, ref())
        assertEquals("rtl", store.load("profile1", ref()).effective.text("readingMode"))
        assertEquals("height", store.load("profile1", ref()).fitOverride)
        store.set("profile1", "fitMode", null, ref())
        assertEquals("width", store.load("profile1", ref()).effective.text("fitMode"))
    }

    @Test fun editsPreserveFutureFieldsAndCannotOverwriteMalformedSavedSettings() = runBlocking<Unit> {
        fun record(raw: String) = LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", "readerPreferences"); put("value", raw) })
        val forward = buildJsonObject { put("defaults", buildJsonObject { put("fontSize", 20); put("future", "retain") }) }.toString()
        database.transaction("profile1") { put(record(forward)) }
        store.set("profile1", "theme", JsonPrimitive("sepia"))
        database.transaction("profile1") {
            val saved = storageJson.parseToJsonElement(entity(LocalCollection.LOCAL_SETTING, "readerPreferences")!!.value.getValue("value").jsonPrimitive.content).jsonObject
            assertEquals(JsonPrimitive("retain"), saved.getValue("defaults").jsonObject["future"])
        }
        val malformed = "{\"defaults\":\"unexpected\"}"
        database.transaction("profile1") { put(record(malformed)) }
        try { store.set("profile1", "theme", JsonPrimitive("black")); fail("Malformed preferences overwritten") }
        catch (_: IllegalArgumentException) { }
        database.transaction("profile1") { assertEquals(record(malformed), entity(LocalCollection.LOCAL_SETTING, "readerPreferences")) }
    }
}

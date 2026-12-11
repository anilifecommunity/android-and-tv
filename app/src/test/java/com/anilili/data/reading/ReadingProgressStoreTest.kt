package com.anilili.data.reading

import android.app.Application
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingProgressStoreTest {
    private lateinit var database: MediaDatabase
    private lateinit var store: ReadingProgressStore
    private val context get() = RuntimeEnvironment.getApplication()
    private fun ref(show: String = "show1", source: String = "source1", kind: MediaKind = MediaKind.MANGA): MediaRef {
        val origin = MediaSourceRef("js", "repository", source, show, IdentityProvenance("fixture"))
        return MediaRef(kind, origin.mediaKey(kind), emptyList(), sourceRef = origin)
    }
    @Before fun open() {
        context.getDatabasePath("reading.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "reading.db"); store = ReadingProgressStore(database)
    }
    @After fun close() { database.close(); context.deleteDatabase("reading.db") }

    @Test fun pinnedAdaptationsMatchTheirAttribution() {
        val ports = Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("progressPorts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("594b2556e69b7ded472b8e6498246716b098c90e58694143b220ab4d76b5e794",
            "87312b1e2e725a34b553bbd9e3a5424a2125b5860210af184844110d022c7cec"),
            ports.map { it.getValue("originalSha256").jsonPrimitive.content })
        ports.forEach { port -> assertEquals(port.getValue("adaptedSha256").jsonPrimitive.content,
            com.anilili.data.extensions.extensionSha256(java.io.File("../" + port.getValue("target").jsonPrimitive.content).readBytes())) }
    }

    @Test fun roundTripAndEveryIdentityBoundaryStaySeparate() = runBlocking<Unit> {
        store.save("profile1", ref(), "chapter1", 3, 20, privateSession = false)
        assertEquals(ReadingPosition(3, 20), store.get("profile1", ref(), "chapter1"))
        assertNull(store.get("profile1", ref(), "chapter2"))
        assertNull(store.get("profile1", ref(show = "show2"), "chapter1"))
        assertNull(store.get("profile1", ref(source = "source2"), "chapter1"))
        assertNull(store.get("profile1", ref(kind = MediaKind.COMIC), "chapter1"))
        assertNull(store.get("profile2", ref(), "chapter1"))
        database.close(); database = MediaDatabase(context, "reading.db"); store = ReadingProgressStore(database)
        assertEquals(ReadingPosition(3, 20), store.get("profile1", ref(), "chapter1"))
    }

    @Test fun mangaAndNovelCompletionRetainThePinnedThreshold() = runBlocking<Unit> {
        store.save("profile1", ref(), "last", 19, 20, false)
        store.save("profile1", ref(), "middle", 10, 20, false)
        store.save("profile1", ref(), "webtoon", 95, 99, false)
        assertTrue(store.isRead("profile1", ref(), "last"))
        assertFalse(store.isRead("profile1", ref(), "middle"))
        assertTrue(store.isRead("profile1", ref(), "webtoon"))
        val novel = ref(kind = MediaKind.NOVEL)
        for ((position, complete) in listOf(949 to false, 950 to true, 960 to true, 1000 to true)) {
            store.save("profile1", novel, "chapter", position, 1000, false)
            assertEquals(complete, store.isRead("profile1", novel, "chapter"))
        }
    }

    @Test fun privateAutosaveDoesNotRememberOrOverwriteButExplicitMarksWork() = runBlocking<Unit> {
        store.save("profile1", ref(), "chapter", 3, 20, true)
        assertNull(store.get("profile1", ref(), "chapter"))
        store.setRead("profile1", ref(), "chapter", true)
        store.save("profile1", ref(), "chapter", 8, 20, true)
        assertEquals(ReadingPosition(0, 0, true), store.get("profile1", ref(), "chapter"))
    }

    @Test fun manualMarkSurvivesAutosaveAndUnmarkResetsEvenASinglePage() = runBlocking<Unit> {
        store.setRead("profile1", ref(), "chapter", true)
        store.save("profile1", ref(), "chapter", 1, 20, false)
        assertEquals(ReadingPosition(1, 20, true), store.get("profile1", ref(), "chapter"))
        assertTrue(store.isRead("profile1", ref(), "chapter"))
        store.setRead("profile1", ref(), "chapter", false)
        assertEquals(ReadingPosition(0, 0), store.get("profile1", ref(), "chapter"))
        assertFalse(store.isRead("profile1", ref(), "chapter"))
        store.save("profile1", ref(), "one-page", 0, 1, false)
        assertTrue(store.isRead("profile1", ref(), "one-page"))
        store.setRead("profile1", ref(), "one-page", false)
        assertFalse(store.isRead("profile1", ref(), "one-page"))
    }

    @Test fun onlyExistingPortableSummaryEntersTheOutboxAndAccountsStayIsolated() = runBlocking<Unit> {
        val first = CloudBinding("account1", "remote1")
        database.transaction("profile1") { activateBinding(first) }
        store.save("profile1", ref(), "chapter", 3, 20, false)
        database.transaction("profile1") {
            val operation = outbox().single()
            assertEquals(LocalCollection.PROGRESS, operation.collection)
            assertEquals(JsonPrimitive(3), operation.value!!["readingPage"])
            assertEquals(JsonPrimitive(false), operation.value["completed"])
            assertFalse("position" in operation.value); assertFalse("total" in operation.value)
            assertFalse("markedRead" in operation.value)
            assertTrue(entities(LocalCollection.READING_POSITION).size == 1)
            signOut(first)
        }
        assertNull(store.get("profile1", ref(), "chapter"))
        database.transaction("profile1") { activateBinding(CloudBinding("account2", "remote2"), replaceExisting = true) }
        assertNull(store.get("profile1", ref(), "chapter"))
        database.transaction("profile1") { activateBinding(first, replaceExisting = true) }
        assertEquals(ReadingPosition(3, 20), store.get("profile1", ref(), "chapter"))
    }

    @Test fun failedSummaryRollsBackLocalPositionAndOutboxTogether() = runBlocking<Unit> {
        database.transaction("profile1") { activateBinding(CloudBinding("account1", "remote1")) }
        database.writableDatabase.execSQL("CREATE TRIGGER reject_progress BEFORE INSERT ON unit_progress BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        try { store.save("profile1", ref(), "chapter", 3, 20, false); fail("Partial reading commit") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertNull(store.get("profile1", ref(), "chapter"))
        database.transaction("profile1") { assertTrue(outbox().isEmpty()) }
    }

    @Test fun manualReadDoesNotEraseAnImportedResumeAnchor() = runBlocking<Unit> {
        val saved = LocalEntity(LocalCollection.PROGRESS, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref())); put("unitId", "chapter")
            put("readingPage", 12); put("readingFraction", 0.5); put("textOffset", 100)
            put("completed", false)
        })
        database.transaction("profile1") { put(saved) }
        repeat(2) { store.setRead("profile1", ref(), "chapter", true) }
        database.transaction("profile1") {
            val marked = entity(LocalCollection.PROGRESS, saved.key)!!.value
            for (field in listOf("readingPage", "readingFraction", "textOffset")) assertEquals(saved.value[field], marked[field])
            assertEquals(JsonPrimitive(true), marked["completed"])
        }
        store.setRead("profile1", ref(), "chapter", false)
        database.transaction("profile1") {
            val reset = entity(LocalCollection.PROGRESS, saved.key)!!.value
            assertEquals(JsonPrimitive(0), reset["readingPage"])
            assertFalse("textOffset" in reset)
        }
    }

    @Test fun novelAnchorsRestoreOnlyAgainstTheSameChapterRevision() = runBlocking<Unit> {
        val novel = ref(kind = MediaKind.NOVEL)
        val revision = "text-sha256-" + "a".repeat(64)
        store.save("profile1", novel, "chapter", 500, 1000, false, 12345, revision)
        assertEquals(500 to 12345, store.novelResume("profile1", novel, "chapter", revision))
        assertEquals(500 to null, store.novelResume("profile1", novel, "chapter", "changed"))
        store.setRead("profile1", novel, "chapter", false)
        assertEquals(0 to null, store.novelResume("profile1", novel, "chapter", revision))
        try { store.save("profile1", novel, "chapter", 0, 1000, false, 0, "https://private.example/chapter"); fail("Raw locator in anchor") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun schemaThreeUpgradeKeepsExistingProgressAndOutbox() = runBlocking<Unit> {
        database.transaction("profile1") { activateBinding(CloudBinding("account1", "remote1")) }
        store.save("profile1", ref(), "chapter", 3, 20, false)
        val before = database.transaction("profile1") { outbox().single() }
        database.writableDatabase.apply { execSQL("DROP TABLE reading_positions"); version = 3 }
        database.close(); database = MediaDatabase(context, "reading.db"); store = ReadingProgressStore(database)
        assertEquals(4, database.readableDatabase.version)
        assertNull(store.get("profile1", ref(), "chapter"))
        database.transaction("profile1") { assertEquals(before, outbox().single()) }
        store.save("profile1", ref(), "chapter", 4, 20, false)
        assertEquals(ReadingPosition(4, 20), store.get("profile1", ref(), "chapter"))
    }

    @Test fun malformedPositionsAndVideoKindsCannotMutateReadingState() = runBlocking<Unit> {
        for ((position, total) in listOf(-1 to 20, 20 to 20, 1 to 0, 0 to -1)) {
            try { store.save("profile1", ref(), "chapter", position, total, false); fail("Invalid position") }
            catch (_: IllegalArgumentException) { }
        }
        try { store.save("profile1", ref(kind = MediaKind.NOVEL), "chapter", 3, 20, false); fail("Invalid novel scale") }
        catch (_: IllegalArgumentException) { }
        try { store.setRead("profile1", ref(kind = MediaKind.ANIME), "chapter", true); fail("Video in reader") }
        catch (_: IllegalArgumentException) { }
        assertNull(store.get("profile1", ref(), "chapter"))
    }
}

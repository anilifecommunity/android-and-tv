package com.anilili.data.library

import android.app.Application
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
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
class SourceLinkedListEditsTest {
    private lateinit var database: MediaDatabase
    private val name = "source-linked-lists.db"
    private val original = WatchlistEntry(42, "Original", null, "OVA", 44, 10)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(original), 5))))))
        database.transaction("profile") { put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(99).copy(format = "TV"))); put("title", "New title"); put("poster", "https://example.test/new.jpg")
        })) }
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun state() = database.transaction("profile") { legacyLibraryState() }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun actualSourcesMembershipRenameAndDeleteSurviveTrackerRefreshThroughSharedPendingIntents() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val source = SourceListStore(database)
        val id = source.page(account).single().id
        source.setMember(account, id, legacyAndroidAnimeRef(42), false, false)
        source.setMember(account, id, legacyAndroidAnimeRef(99), true, false)
        assertEquals(CustomListOps(adds = mapOf("keep" to listOf(99)), removes = mapOf("keep" to listOf(42))), state().customListOps)
        val revision = database.changes.value
        source.setMember(account, id, legacyAndroidAnimeRef(99), true, false)
        assertEquals(revision, database.changes.value)
        source.rename(account, id, "Renamed")
        val ops = state().customListOps
        assertEquals(listOf("Renamed"), ops.creates); assertEquals(listOf("Keep"), ops.deletes)
        assertEquals(mapOf("renamed" to listOf(99)), ops.adds)
        database.transaction("profile") { hydrateLegacyLists(account, listOf("Keep"), mapOf("keep" to listOf(original))) }
        assertEquals(id, source.page(account).single().id)
        assertEquals("Renamed", source.get(account, id)!!.name)
        val entry = state().customLists.single().entries.single()
        assertEquals(99, entry.anilistId); assertEquals("New title", entry.title); assertEquals("TV", entry.format)
        assertEquals("https://example.test/new.jpg", entry.cover); assertEquals(ops, state().customListOps)
        assertTrue(source.delete(account, id)); assertFalse(source.delete(account, id))
        database.transaction("profile") { hydrateLegacyLists(account, listOf("Keep", "Renamed"), mapOf("keep" to listOf(original), "renamed" to listOf(original.copy(anilistId = 99)))) }
        assertTrue(source.page(account).isEmpty()); assertTrue(state().customLists.isEmpty())
        assertEquals(listOf("Keep", "Renamed"), state().customListOps.deletes)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertTrue(SourceListStore(database).page(account).isEmpty())
    }

    @Test fun capturedEmptyMalChoiceRetainsTheLinkedListWhenItsLastAnimeIsRemoved() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val source = SourceListStore(database)
        val id = source.page(account).single().id
        source.setMember(account, id, legacyAndroidAnimeRef(42), false, keepEmptyMalList = true)
        val ops = state().customListOps
        assertEquals(listOf("Keep"), ops.creates); assertEquals(mapOf("keep" to listOf(42)), ops.removes)
        database.transaction("profile") { hydrateLegacyLists(account, emptyList(), emptyMap()) }
        assertEquals(id, source.page(account).single().id); assertEquals(0L, source.count(account, id))
        assertEquals(ops, state().customListOps)
    }

    @Test fun genericAnimeAndLinkedReadingEditsDoNotBecomeTrackerOperations() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val source = SourceListStore(database)
        val linked = source.page(account).single().id
        val manga = MediaRef(MediaKind.MANGA, "al-42", listOf(MediaAlias("anilist:manga", JsonPrimitive(42), true, IdentityProvenance("fixture"))))
        database.transaction("profile") { put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(manga)); put("title", "Manga") })) }
        source.setMember(account, linked, manga, true, false)
        val generic = source.create(account, "Generic", legacyAndroidAnimeRef(99))
        source.rename(account, generic.id, "Local category")
        source.setMember(account, generic.id, legacyAndroidAnimeRef(99), false, true)
        assertTrue(source.delete(account, generic.id))
        assertTrue(state().customListOps.isEmpty)
        assertEquals(original, state().customLists.single().entries.single())
        assertTrue(source.members(account, linked).contains(manga))
    }

    @Test fun rejectedIntentRollsBackTheSourcesMemberAndOrderingWithNoSuccessPublication() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val source = SourceListStore(database)
        val id = source.page(account).single().id
        val before = snapshot(); val revision = database.changes.value
        database.writableDatabase.execSQL("CREATE TRIGGER reject_list_intent BEFORE INSERT ON anime_local WHEN NEW.entity_key LIKE 'list-add:%' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        try { source.setMember(account, id, legacyAndroidAnimeRef(99), true, false); fail("Rejected intent committed") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        database.writableDatabase.execSQL("DROP TRIGGER reject_list_intent")
        source.setMember(account, id, legacyAndroidAnimeRef(99), true, false)
        assertEquals(listOf(99, 42), state().customLists.single().entries.map { it.anilistId })
        assertEquals(mapOf("keep" to listOf(99)), state().customListOps.adds)
    }
}

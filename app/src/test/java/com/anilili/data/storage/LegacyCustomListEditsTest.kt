package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
import java.io.IOException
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
class LegacyCustomListEditsTest {
    private lateinit var database: MediaDatabase
    private val name = "custom-list-edits.db"
    private val card = WatchlistEntry(42, "List title", null, "OVA", 44, 99)
    private val history = HistoryEntry(42, "Playing", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(card, WatchlistEntry(-42, "Native", null)), 20), CustomList("Other", emptyList(), 30))),
            "history" to storageJson.encodeToString(listOf(history)),
        )))
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun createRenameMembershipAndDeleteKeepCanonicalIdsMixedMembersAndLocalSettings() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val sourceLists = SourceListStore(database)
        val id = sourceLists.page(account).single { it.name == "Keep" }.id
        val manga = MediaRef(MediaKind.MANGA, "al-700", listOf(MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))))
        val modeKey = listKindsSettingKey("profile", "guest", id)
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(manga)); put("title", "Manga") }))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", modeKey); put("value", JsonArray(listOf(JsonPrimitive("ANIME")))) }))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", "hiddenLibraryListIds"); put("value", JsonArray(listOf(JsonPrimitive(id)))) }))
        }
        sourceLists.setMember(account, id, manga, true)
        assertEquals("New", database.transaction("profile") { createLegacyList(account, " New ") })
        assertEquals("Renamed", database.transaction("profile") { renameLegacyList(account, "keep", "Renamed") })
        assertEquals(id, sourceLists.page(account).single { it.name == "Renamed" }.id)
        assertEquals(setOf(MediaKind.ANIME), sourceLists.get(account, id)!!.kinds)
        val added = WatchlistEntry(99, "Added", null)
        assertTrue(database.transaction("profile") { setLegacyListMember(account, "renamed", added, true, false) })
        assertTrue(database.transaction("profile") { setLegacyListMember(account, "Renamed", WatchlistEntry(-88, "Native new", null), true, false) })
        val revision = database.changes.value
        assertFalse(database.transaction("profile") { setLegacyListMember(account, "Renamed", added, true, false) })
        assertEquals("Renamed", database.transaction("profile") { renameLegacyList(account, "Renamed", "Renamed") })
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState(); val list = state.customLists.single { it.name == "Renamed" }
            assertEquals(listOf(-88, 99, 42, -42), list.entries.map { it.anilistId }); assertEquals(20L, list.createdAt)
            assertEquals(card, list.entries.single { it.anilistId == 42 }); assertEquals(listOf(history), state.history)
            assertEquals(listOf(42, 99), state.customListOps.adds.getValue("renamed"))
            assertEquals(listOf("Keep"), state.customListOps.deletes)
            assertNotNull(entity(LocalCollection.LOCAL_SETTING, modeKey))
            assertEquals(JsonArray(listOf(JsonPrimitive(id))), entity(LocalCollection.LOCAL_SETTING, "hiddenLibraryListIds")!!.value["value"])
        }
        assertTrue(SourceListStore(database).members(account, id).contains(manga))
        assertTrue(database.transaction("profile") { deleteLegacyList(account, "Renamed") })
        database.transaction("profile") {
            assertNull(entity(LocalCollection.LIST, id)); assertNull(entity(LocalCollection.LOCAL_SETTING, modeKey))
            assertTrue(animeLocalRows(null).none { it.parentId == id }); assertEquals(listOf(history), legacyLibraryState().history)
            assertNotNull(entity(LocalCollection.LIBRARY, "MANGA:al-700"))
        }
    }

    @Test fun emptyMalListRemainsPendingAndSettlementKeepsNewerMembershipEdits() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        assertTrue(database.transaction("profile") { setLegacyListMember(account, "Other", card, true, true) })
        assertTrue(database.transaction("profile") { setLegacyListMember(account, "Other", card, false, true) })
        val sending = database.transaction("profile") {
            val state = legacyLibraryState()
            assertTrue(state.customLists.single { it.name == "Other" }.entries.isEmpty())
            assertEquals(listOf("Other"), state.customListOps.creates)
            assertEquals(listOf(42), state.customListOps.removes.getValue("other"))
            state.customListOps
        }
        assertTrue(database.transaction("profile") { setLegacyListMember(account, "Keep", WatchlistEntry(99, "Later", null), true, false) })
        assertTrue(database.transaction("profile") { settleLegacyListOps(account, sending, CustomListOps(creates = listOf("Other"))) })
        database.transaction("profile") {
            assertEquals(CustomListOps(creates = listOf("Other"), adds = mapOf("keep" to listOf(99))), legacyLibraryState().customListOps)
        }
        val revision = database.changes.value
        assertFalse(database.transaction("profile") { settleLegacyListOps(account, CustomListOps(), CustomListOps()) })
        assertEquals(revision, database.changes.value)
    }

    @Test fun collisionsInvalidMembershipAndStaleAccountsCannotPartiallyEditListsOrQueues() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        SourceListStore(database).create(account, "Generic")
        val before = snapshot(); val revision = database.changes.value
        database.transaction("profile") {
            assertNull(createLegacyList(account, " ")); assertNull(createLegacyList(account, "keep")); assertNull(createLegacyList(account, "generic"))
            assertNull(renameLegacyList(account, "Keep", "Other")); assertNull(renameLegacyList(account, "Keep", "Generic"))
            assertNull(renameLegacyList(account, "Missing", "New")); assertFalse(deleteLegacyList(account, "Missing"))
        }
        try { database.transaction("profile") { setLegacyListMember(account, "Keep", card.copy(anilistId = 99, averageScore = 101), true, false) }; fail("Invalid member accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { createLegacyList(account, "New") }; fail("Stale edit accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { createLegacyList(current, "New") }; fail("Nonlocal edit accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun interruptionRollsBackNewParentMembershipAndPendingOperationsWithClaimedOutbox() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertEquals("New", createLegacyList(account, "New")); assertTrue(setLegacyListMember(account, "New", card, true, false))
            throw IOException("fixture interruption")
        }; fail("Interrupted list committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertEquals("New", database.transaction("profile") { createLegacyList(account, "New") })
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}

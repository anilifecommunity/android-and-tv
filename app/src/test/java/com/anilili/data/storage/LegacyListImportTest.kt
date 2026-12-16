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
class LegacyListImportTest {
    private lateinit var database: MediaDatabase
    private val name = "list-import.db"
    private val original = WatchlistEntry(42, "Existing", null, "OVA", 44, 99)
    private val history = HistoryEntry(42, "Playing", null, 2.5, provider = "chosen", category = "sub", positionMs = 123, durationMs = 456)
    private val incoming = listOf(
        CustomList("KEEP", listOf(original.copy(title = "Do not replace"), WatchlistEntry(99, "Fresh", null, addedAt = 999), WatchlistEntry(-88, "Native fresh", null, addedAt = 888))),
        CustomList("After", listOf(WatchlistEntry(100, "First duplicate wins", null, addedAt = 9), WatchlistEntry(100, "Ignored", null, addedAt = 10)), 44),
        CustomList("after", listOf(WatchlistEntry(101, "Second batch", null, addedAt = 8)), 999),
    )
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf(
            "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(original, WatchlistEntry(-42, "Native original", null)), 20), CustomList("Other", emptyList(), 30))),
            "history" to storageJson.encodeToString(listOf(history)),
        )))
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }

    @Test fun importRetainsIdsSettingsMixedMembersOriginalTimesAndAppendsBeyondAliasOrderGaps() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val sourceLists = SourceListStore(database)
        val id = sourceLists.page(account).single { it.name == "Keep" }.id
        val modeKey = listKindsSettingKey("profile", "guest", id)
        val manga = MediaRef(MediaKind.MANGA, "al-700", listOf(MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))))
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(manga)); put("title", "Manga") }))
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", modeKey); put("value", JsonArray(listOf(JsonPrimitive("ANIME")))) }))
            val parents = entities(LocalCollection.LIST)
            parents.forEach { put(LocalEntity(it.collection, JsonObject(it.value - "position"))) }
            animeLocalRows(null).filter { it.value["role"] == JsonPrimitive("list-alias") }.forEach { alias ->
                val order = if (alias.value["name"] == JsonPrimitive("Keep")) 100 else 200
                put(LocalEntity(alias.collection, JsonObject(alias.value + ("position" to JsonPrimitive(order)))))
            }
        }
        sourceLists.setMember(account, id, manga, true)
        assertEquals(1, database.transaction("profile") { importLegacyLists(account, incoming) })
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState()
            assertEquals(listOf("Keep", "Other", "After"), state.customLists.map { it.name })
            val keep = state.customLists.first()
            assertEquals(listOf(99, -88, 42, -42), keep.entries.map { it.anilistId })
            assertEquals(999L, keep.entries[0].addedAt); assertEquals(888L, keep.entries[1].addedAt)
            assertEquals(original, keep.entries[2]); assertEquals(20L, keep.createdAt)
            val added = state.customLists.last()
            assertEquals(44L, added.createdAt); assertEquals(listOf(101, 100), added.entries.map { it.anilistId })
            assertEquals(listOf(8L, 9L), added.entries.map { it.addedAt }); assertEquals("First duplicate wins", added.entries.last().title)
            assertEquals(listOf(history), state.history)
            assertEquals(CustomListOps(creates = listOf("After"), adds = mapOf("keep" to listOf(99), "after" to listOf(100, 101))), state.customListOps)
            assertNotNull(entity(LocalCollection.LOCAL_SETTING, modeKey))
        }
        assertEquals(id, SourceListStore(database).page(account).single { it.name == "Keep" }.id)
        assertTrue(SourceListStore(database).members(account, id).contains(manga))
        val revision = database.changes.value
        assertEquals(0, database.transaction("profile") { importLegacyLists(account, incoming) })
        assertEquals(revision, database.changes.value)
    }

    @Test fun genericNameCollisionOrMalformedLaterListRollsBackTheWholeImport() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        SourceListStore(database).create(account, "Generic")
        val before = snapshot(); val revision = database.changes.value
        for (batch in listOf(
            listOf(incoming[1], CustomList("Generic", listOf(original))),
            listOf(incoming[1], CustomList("Bad", listOf(original.copy(averageScore = 101)))),
            listOf(incoming[1], CustomList(" ", emptyList())),
            listOf(incoming[1], CustomList("Bad ID", listOf(original.copy(anilistId = 0)))),
        )) {
            try { database.transaction("profile") { importLegacyLists(account, batch) }; fail("Invalid import accepted") }
            catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun staleAccountsAndNonlocalOriginsCannotImportLists() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { importLegacyLists(account, incoming) }; fail("Stale import accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { importLegacyLists(current, incoming) }; fail("Nonlocal import accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun interruptionKeepsOriginalListsQueuesAndClaimsAfterReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { importLegacyLists(account, incoming); throw IOException("fixture interruption") }
            fail("Interrupted import committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertEquals(1, database.transaction("profile") { importLegacyLists(account, incoming) })
        database.transaction("profile") { assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).all { it.collection.portable }) }
    }
}

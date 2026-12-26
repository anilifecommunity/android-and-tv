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
class LegacyListHydrationTest {
    private lateinit var database: MediaDatabase
    private val name = "list-hydration.db"
    private fun card(id: Int, date: Long = 5) = WatchlistEntry(id, "Title $id", null, addedAt = date)
    private val manga = MediaRef(MediaKind.MANGA, "al-42", listOf(MediaAlias("anilist:manga", JsonPrimitive(42), true, IdentityProvenance("fixture"))))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication(); context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("custom_lists" to storageJson.encodeToString(listOf(
            CustomList("Keep", listOf(card(42), card(-42, 3)), 20), CustomList("Other", listOf(card(43)), 30), CustomList("Empty", emptyList(), 40),
        )))))
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun state() = database.transaction("profile") { legacyLibraryState() }
    private suspend fun snapshot() = database.transaction("profile") { LocalCollection.entries.associateWith { entities(it) } to outbox(true) }
    private suspend fun hydrate(names: List<String>, members: Map<String, List<WatchlistEntry>>, account: AccountScope? = null): Boolean {
        val captured = account ?: database.accountScope("profile")
        return database.transaction("profile") { hydrateLegacyLists(captured, names, members) }
    }
    private suspend fun addManga(account: AccountScope, parent: String) {
        database.transaction("profile") { put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(manga)); put("title", "Manga")
        })) }
        SourceListStore(database).setMember(account, parent, manga, true)
    }

    @Test fun signInKeepsGuestListsWithoutUploadingThemOrMaskingLaterAccountDeletes() = runBlocking<Unit> {
        database.transaction("profile") {
            clearLegacyTrackerState(accountScope(), requeueDeviceLists = false)
        }
        repeat(2) { hydrate(listOf("KEEP"), mapOf("keep" to listOf(card(77)))) }
        val local = state()
        assertTrue(local.customListOps.isEmpty)
        assertEquals(setOf(42, -42, 77), local.customLists.single { it.name == "KEEP" }.entries.map { it.anilistId }.toSet())
        assertEquals(43, local.customLists.single { it.name == "Other" }.entries.single().anilistId)
        assertTrue(local.customLists.any { it.name == "Empty" })
        hydrate(listOf("Other"), mapOf("other" to listOf(card(43))))
        hydrate(emptyList(), emptyMap())
        val after = state()
        assertFalse(after.customLists.any { it.name == "Other" })
        assertEquals(setOf(42, -42), after.customLists.single { listKey(it.name) == "keep" }.entries.map { it.anilistId }.toSet())
        assertTrue(after.customListOps.isEmpty)
    }

    @Test fun refreshKeepsQueuedChoicesMixedMembersStableIdsAndSettingsWithoutTrackerEcho() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val source = SourceListStore(database)
        val keep = source.page(account).single { it.name == "Keep" }
        val generic = source.create(account, "Generic")
        addManga(account, keep.id)
        val visibility = listKindsSettingKey("profile", "guest", keep.id)
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LOCAL_SETTING, buildJsonObject { put("key", visibility); put("value", JsonArray(listOf(JsonPrimitive("ANIME")))) }))
            assertTrue(setLegacyListMember(account, "Keep", card(7), true, false))
            assertTrue(setLegacyListMember(account, "Keep", card(42), false, false))
        }
        val ops = state().customListOps
        val remote = mapOf("keep" to listOf(card(42, 99), card(9, 50)))
        assertTrue(hydrate(listOf("KEEP", "Other"), remote))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val state = legacyLibraryState(); val list = state.customLists.single { it.name == "KEEP" }
            assertEquals(listOf(7, 9, -42), list.entries.map { it.anilistId }); assertEquals(20L, list.createdAt)
            assertTrue(state.customLists.single { it.name == "Other" }.entries.isEmpty())
            assertFalse(state.customLists.any { it.name == "Empty" })
            assertEquals(ops, state.customListOps); assertNotNull(entity(LocalCollection.LOCAL_SETTING, visibility))
        }
        val lists = SourceListStore(database)
        assertEquals(keep.id, lists.page(account).single { it.name == "KEEP" }.id)
        assertTrue(lists.members(account, keep.id).contains(manga))
        assertEquals(generic.id, lists.page(account).single { it.name == "Generic" }.id)
        val committed = snapshot(); val revision = database.changes.value
        assertFalse(hydrate(listOf("KEEP", "Other"), remote)); assertEquals(committed, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun removedRemoteListDropsOnlyManagedAnimeAndPreservesReadingAndSourceOnlyMembers() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val lists = SourceListStore(database)
        val keep = lists.page(account).single { it.name == "Keep" }
        addManga(account, keep.id)
        val novel = MediaRef(MediaKind.NOVEL, "al-700", listOf(MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))), "NOVEL")
        val exactResume = LocalEntity(LocalCollection.READING_POSITION, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(novel)); put("unitId", "chapter:7"); put("position", 421); put("total", 1000)
        })
        database.transaction("profile") {
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(novel)); put("title", "Novel") }))
            put(exactResume)
        }
        lists.setMember(account, keep.id, novel, true)
        assertTrue(hydrate(emptyList(), emptyMap()))
        val remaining = lists.page(account).single()
        assertEquals(keep.id, remaining.id); assertEquals("Keep", remaining.name)
        assertEquals(setOf(manga.target, novel.target, legacyAndroidAnimeRef(-42).target), lists.members(account, keep.id).map { it.target }.toSet())
        database.transaction("profile") { assertEquals(exactResume, entity(exactResume.collection, exactResume.key)) }
        assertEquals(listOf(-42), state().customLists.single().entries.map { it.anilistId })
        val revision = database.changes.value
        assertFalse(hydrate(emptyList(), emptyMap())); assertEquals(revision, database.changes.value)
    }

    @Test fun pendingRenameAndEmptyMalListSurviveRefreshWithTheirOriginalIdentity() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val lists = SourceListStore(database)
        val original = lists.page(account).single { it.name == "Keep" }.id
        database.transaction("profile") {
            assertEquals("Renamed", renameLegacyList(account, "Keep", "Renamed"))
            assertEquals("MAL empty", createLegacyList(account, "MAL empty"))
        }
        val ops = state().customListOps
        assertTrue(hydrate(listOf("Keep"), mapOf("keep" to listOf(card(99)))))
        assertEquals(original, lists.page(account).single { it.name == "Renamed" }.id)
        val actual = state()
        assertEquals(setOf("Renamed", "MAL empty"), actual.customLists.map { it.name }.toSet())
        assertEquals(setOf(42, -42), actual.customLists.single { it.name == "Renamed" }.entries.map { it.anilistId }.toSet())
        assertEquals(ops, actual.customListOps)
        assertFalse(hydrate(listOf("Keep"), mapOf("keep" to listOf(card(99)))))
    }

    @Test fun existingMembershipKeepsItsDateWhileRemoteCardsAndLongNamesRemainExact() = runBlocking<Unit> {
        val longName = "A remote list name longer than the local creation limit"
        val remote = mapOf("keep" to listOf(card(42, 999).copy(title = "Fresh title", averageScore = 80)), listKey(longName) to listOf(card(99, 15)))
        assertTrue(hydrate(listOf("Keep", longName), remote))
        val actual = state()
        val entry = actual.customLists.single { it.name == "Keep" }.entries.single { it.anilistId == 42 }
        assertEquals(5L, entry.addedAt); assertEquals("Fresh title", entry.title); assertEquals(80, entry.averageScore)
        assertEquals(15L, actual.customLists.single { it.name == longName }.entries.single().addedAt)
        assertFalse(hydrate(listOf("Keep", longName), remote))
    }

    @Test fun nameCollisionAndMalformedLaterRowsRollBackEverything() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        SourceListStore(database).create(account, "Generic")
        val before = snapshot(); val revision = database.changes.value
        for ((names, members) in listOf(
            listOf("New", "Generic") to mapOf("new" to listOf(card(99))),
            listOf("New", " ") to mapOf("new" to listOf(card(99))),
            listOf("New") to mapOf("new" to listOf(card(99), card(7).copy(averageScore = 101))),
            listOf("New") to mapOf("new" to listOf(card(0))),
            listOf("New") to mapOf("New" to listOf(card(7))),
        )) {
            try { hydrate(names, members); fail("Invalid hydration accepted") }
            catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun staleScopeAndNonlocalOriginsCannotReconcileLists() = runBlocking<Unit> {
        val account = database.accountScope("profile"); val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val before = snapshot(); val revision = database.changes.value
        try { hydrate(listOf("New"), emptyMap(), account); fail("Stale scope accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { hydrateLegacyLists(current, listOf("New"), emptyMap()) }; fail("Nonlocal hydration accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun interruptionPreservesListsPendingChoicesAndClaimedOperationsAcrossReopen() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile"); val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertTrue(hydrateLegacyLists(account, listOf("Keep", "New"), mapOf("keep" to listOf(card(99))))); throw IOException("fixture interruption")
        }; fail("Interrupted hydration committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
    }
}

package com.anilili.data.storage

import android.app.Application
import com.anilili.data.library.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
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
class LegacyHistoryRemovalTest {
    private lateinit var database: MediaDatabase
    private val name = "history-removal.db"
    private val rows = listOf(42, 77).map { id -> HistoryEntry(id, "Title $id", null, 2.0, provider = "chosen", category = "dub",
        positionMs = 123, durationMs = 456, updatedAt = id.toLong(), watchedEpisodes = setOf(1.0),
        resumePoints = mapOf("2" to EpisodeResume(123, 456))) }
    private val saved = WatchlistEntry(42, "Saved title", null, addedAt = 10)
    private fun source() = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(rows), "watchlist" to storageJson.encodeToString(listOf(saved)),
        "custom_lists" to storageJson.encodeToString(listOf(CustomList("Keep", listOf(saved), 20))),
        "local_watched" to storageJson.encodeToString(listOf(WatchedEntry(88, "Finished", null, watchedAt = 30))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(99, 5), DismissedRemoteRow(42, 1))),
    ))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
        database.importLegacyProfile("profile", source())
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun snapshot() = database.transaction("profile") {
        LocalCollection.entries.associateWith { entities(it) } to outbox(true)
    }

    @Test fun removalPreservesClocksExplicitFlagsAliasesAndOtherOwnersAcrossReopen() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val key = "ANIME:al-42"
        val ref = legacyAndroidAnimeRef(42).copy(aliases = legacyAndroidAnimeRef(42).aliases +
            MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture")))
        val novel = MediaRef(MediaKind.NOVEL, "al-700", listOf(
            MediaAlias("anilist:manga", JsonPrimitive(700), true, IdentityProvenance("fixture"))), "NOVEL")
        val reading = LocalEntity(LocalCollection.READING_POSITION, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(novel)); put("unitId", "chapter-9")
            put("position", 723); put("total", 1000); put("markedRead", false)
        })
        database.transaction("profile") {
            val library = requireNotNull(entity(LocalCollection.LIBRARY, key))
            put(LocalEntity(library.collection, JsonObject(library.value + ("ref" to storageJson.encodeToJsonElement(ref)))))
            put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(novel)); put("title", "Novel"); put("currentUnitId", "chapter-9")
            }))
            put(reading)
        }
        val before = snapshot(); val state = database.transaction("profile") { legacyLibraryState() }
        assertEquals(setOf(42), database.transaction("profile") { removeLegacyHistory(account, setOf(42, 1234), mapOf(42 to 8)) })
        val revision = database.changes.value
        assertTrue(database.transaction("profile") { removeLegacyHistory(account, setOf(42), mapOf(42 to 99)) }.isEmpty())
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            val after = legacyLibraryState()
            assertEquals(listOf(77), after.history.map { it.anilistId })
            assertEquals(state.watchlist, after.watchlist); assertEquals(state.watched, after.watched)
            assertEquals(state.customLists, after.customLists); assertEquals(state.customListOps, after.customListOps)
            assertEquals(state.remoteStatuses, after.remoteStatuses); assertEquals(state.remoteScores, after.remoteScores)
            assertEquals(listOf(DismissedRemoteRow(99, 5), DismissedRemoteRow(42, 8)), after.dismissals)
            assertEquals(before.first.getValue(LocalCollection.PROGRESS), entities(LocalCollection.PROGRESS))
            assertEquals(reading, entity(reading.collection, reading.key))
            assertEquals(JsonPrimitive("chapter-9"), entity(LocalCollection.LIBRARY, "NOVEL:al-700")!!.value["currentUnitId"])
            val library = requireNotNull(entity(LocalCollection.LIBRARY, key))
            assertEquals(ref, library.ref); assertNull(library.value["currentUnitId"]); assertNotNull(library.value["savedAt"])
            assertNotNull(entity(LocalCollection.ANIME_LOCAL, "unit:42:legacy-episode:1"))
            assertNotNull(legacySection("history")); assertTrue(migrationComplete(LEGACY_RICH_MIGRATION))
        }
    }

    @Test fun clearUsesCurrentIdsAndAppendsOnlyActualRemovalsIncludingNullProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        assertTrue(IncognitoMode.set(true))
        val revision = database.changes.value
        assertEquals(setOf(42, 77), database.transaction("profile") {
            val current = legacyLibraryState().history.map { it.anilistId }.toSet()
            removeLegacyHistory(account, current, mapOf(42 to 8, 77 to null))
        })
        assertEquals(revision + 1, database.changes.value)
        database.transaction("profile") {
            assertTrue(legacyLibraryState().history.isEmpty())
            assertEquals(listOf(DismissedRemoteRow(99, 5), DismissedRemoteRow(42, 8), DismissedRemoteRow(77)), legacyLibraryState().dismissals)
            assertNotNull(entity(LocalCollection.ANIME_LOCAL, "unit:77:legacy-episode:2"))
        }
        val before = snapshot(); val noChange = database.changes.value
        assertTrue(database.transaction("profile") { removeLegacyHistory(account, setOf(1234), mapOf(1234 to 7)) }.isEmpty())
        assertEquals(before, snapshot()); assertEquals(noChange, database.changes.value)
    }

    @Test fun invalidOrStaleAndNonlocalMutationsCannotRemoveAnything() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        for (dismissal in listOf(mapOf(77 to 1), mapOf(42 to -1))) {
            try { database.transaction("profile") { removeLegacyHistory(account, setOf(42), dismissal) }; fail("Invalid dismissal accepted") }
            catch (_: IllegalArgumentException) { }
        }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val bound = snapshot(); val boundRevision = database.changes.value
        try { database.transaction("profile") { removeLegacyHistory(account, setOf(42)) }; fail("Stale scope accepted") }
        catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) { removeLegacyHistory(current, setOf(42)) }; fail("Nonlocal removal accepted") }
            catch (_: IllegalStateException) { }
        }
        assertEquals(bound, snapshot()); assertEquals(boundRevision, database.changes.value)
    }

    @Test fun multipleRemovalsAndBoundClaimsRollbackTogetherOnInterruption() = runBlocking<Unit> {
        val all = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); all.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertEquals(setOf(42, 77), removeLegacyHistory(account, setOf(42, 77), mapOf(42 to 3, 77 to null)))
            throw IOException("fixture interruption")
        }; fail("Interrupted removal committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertEquals(setOf(42), database.transaction("profile") { removeLegacyHistory(account, setOf(42)) })
        database.transaction("profile") {
            assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).any { !it.sent })
            assertTrue(outbox(true).all { it.collection.portable })
        }
    }

    @Test fun dismissalOrderOverflowRollsBackAlreadyRemovedHistoryAndPointers() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.ANIME_LOCAL, "dismissal:99"))
            put(LocalEntity(row.collection, JsonObject(row.value + ("position" to JsonPrimitive(Int.MAX_VALUE)))))
        }
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") { removeLegacyHistory(account, setOf(42, 77), mapOf(42 to 9, 77 to null)) }; fail("Overflow accepted") }
        catch (_: IllegalStateException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }
}

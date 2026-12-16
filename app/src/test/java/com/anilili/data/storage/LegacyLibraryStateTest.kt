package com.anilili.data.storage

import android.app.Application
import android.content.ContentValues
import com.anilili.data.library.*
import com.anilili.data.model.legacyAndroidAnimeRef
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
class LegacyLibraryStateTest {
    private lateinit var database: MediaDatabase
    private val name = "legacy-state.db"
    private val saved = WatchlistEntry(42, "Saved title", "file:///sdcard/saved.png", "MOVIE", 90, 10)
    private val history = HistoryEntry(42, "History title", "https://example.org/history.jpg", 3.5, "Special", "selected-provider", "DUB",
        13_000, 24_000, 30, setOf(1.0), true,
        linkedMapOf("1" to EpisodeResume(100, 200), "3" to EpisodeResume(50, 100),
            "3.5" to EpisodeResume(13_000, 24_000), "4" to EpisodeResume(5000, 25_000)), 5.0, setOf(2.0))
    private val watched = listOf(WatchedEntry(-42, "Catalogue", "file:///sdcard/catalogue.png", "ONA", 70, 12, 25),
        WatchedEntry(42, "Watched title", null, "TV", 80, 24, 26))
    private val lists = listOf(CustomList("Later", listOf(saved.copy(title = "List title", cover = null, format = "OVA", averageScore = 44, addedAt = 99),
        WatchlistEntry(-42, "List catalogue", null, addedAt = 88)), 90), CustomList("Earlier", listOf(saved), 20))
    private val ops = CustomListOps(listOf("Later"), listOf("Later"), mapOf("later" to listOf(42, -42)), mapOf("removed" to listOf(99)))
    private fun source() = LegacyMediaSnapshot(mapOf(
        "watchlist" to storageJson.encodeToString(listOf(saved)), "history" to storageJson.encodeToString(listOf(history)),
        "local_watched" to storageJson.encodeToString(watched), "custom_lists" to storageJson.encodeToString(lists),
        "custom_list_ops" to storageJson.encodeToString(ops),
        "remote_statuses" to storageJson.encodeToString(listOf(RemoteListStatus(99, "CURRENT"), RemoteListStatus(42, "PAUSED"))),
        "remote_scores" to storageJson.encodeToString(listOf(RemoteListScore(99, 7.5), RemoteListScore(42, 8.5))),
        "dismissed_remote_history" to storageJson.encodeToString(listOf(DismissedRemoteRow(42, 10), DismissedRemoteRow(99))),
        "pending_saved_sync" to "[99,42]", "watch_activity_days" to "{\"20784\":2,\"-1\":0}",
    ), buildJsonObject { put("showSkipButton", false); put("defaultQuality", "1080p") })

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }

    private fun assertRich(state: LegacyLibraryState) {
        assertEquals(listOf(saved), state.watchlist); assertEquals(listOf(history), state.history)
        assertEquals(watched, state.watched); assertEquals(lists, state.customLists); assertEquals(ops, state.customListOps)
        assertEquals(listOf(RemoteListStatus(99, "CURRENT"), RemoteListStatus(42, "PAUSED")), state.remoteStatuses)
        assertEquals(listOf(RemoteListScore(99, 7.5), RemoteListScore(42, 8.5)), state.remoteScores)
        assertEquals(listOf(DismissedRemoteRow(42, 10), DismissedRemoteRow(99)), state.dismissals)
        assertEquals(listOf(99, 42), state.pendingSavedSync); assertEquals(mapOf(20784L to 2, -1L to 0), state.activityDays)
    }

    @Test fun richFacadeStateSurvivesReopenWithoutReadingRecoveryTextOrDuplicatingClocks() = runBlocking<Unit> {
        assertTrue(database.importLegacyProfile("profile", source()))
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.writableDatabase.execSQL("DELETE FROM legacy_sections") // Prove recovery text is not the facade owner.
        database.transaction("profile") {
            assertRich(legacyLibraryState())
            assertEquals(2, entities(LocalCollection.LIBRARY).size) // Remote-only99 does not become a saved title.
            assertTrue(outbox(true).isEmpty())
            val inferred = entities(LocalCollection.PROGRESS).single { it.value["unitId"] == JsonPrimitive("legacy-episode:3") }
            assertFalse(inferred.portableValue().getValue("completed").jsonPrimitive.boolean)
            assertEquals(50L, inferred.value.getValue("positionMs").jsonPrimitive.long)
            assertTrue(legacyLibraryState().history.single().isEpisodeWatched(3.0))
            assertFalse(legacyLibraryState().history.single().isEpisodeWatched(2.0))
            val library = entities(LocalCollection.LIBRARY).single { it.ref!!.anilistAnimeIdOrNull() == 42 }
            put(LocalEntity(library.collection, JsonObject(library.value + ("updatedAt" to JsonPrimitive(999)))))
            assertEquals(listOf(history), legacyLibraryState().history) // Generic item edits are not playback recency.
            for (row in animeLocalRows(null)) {
                assertFalse(row.value.keys.any { it in setOf("positionMs", "durationMs", "resumePoints") })
                assertThrows(IllegalArgumentException::class.java) { row.portableValue() }
            }
        }
    }

    @Test fun stableListAliasesSurviveRenameAndOnlyParentMetadataCascadesOnDelete() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        database.transaction("profile") {
            val parent = entities(LocalCollection.LIST).single { it.value["name"] == JsonPrimitive("Later") }
            val alias = animeLocalRows(null).single { it.parentId == parent.key && it.value["role"] == JsonPrimitive("list-alias") }
            put(LocalEntity(LocalCollection.LIST, JsonObject(parent.value + ("name" to JsonPrimitive("Renamed")))))
            assertEquals(lists.first().copy(name = "Renamed"), legacyLibraryState().customLists.first())
            assertEquals(alias, entity(LocalCollection.ANIME_LOCAL, alias.key))
            remove(LocalCollection.LIST, parent.key)
            assertEquals(listOf(lists.last()), legacyLibraryState().customLists)
            assertTrue(animeLocalRows(null).none { it.parentId == parent.key })
            assertEquals(listOf(history), legacyLibraryState().history)
            assertEquals(ops, legacyLibraryState().customListOps)
        }
    }

    @Test fun remoteOnlyRecordsBeyondOnePageRetainTheirOrderAndAreNotTruncated() = runBlocking<Unit> {
        val statuses = (1..1001).map { RemoteListStatus(it, "CURRENT") }
        database.importLegacyProfile("profile", LegacyMediaSnapshot(mapOf("remote_statuses" to storageJson.encodeToString(statuses))))
        database.transaction("profile") {
            assertEquals(statuses, legacyLibraryState().remoteStatuses)
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty())
        }
    }

    @Test fun localRoleSchemasRejectCredentialsClocksWrongIdentitiesAndRemoteWrites() = runBlocking<Unit> {
        val row = legacyLocalRow("pending", 42) { put("position", 0) }
        val invalid = listOf(
            row.value + ("position" to JsonPrimitive(-1)), row.value + ("position" to JsonPrimitive("1")),
            row.value + ("token" to JsonPrimitive("private-fixture")), row.value + ("positionMs" to JsonPrimitive(20)),
            row.value + ("ref" to storageJson.encodeToJsonElement(legacyAndroidAnimeRef(99))),
            row.value + ("role" to JsonPrimitive("unsupported")), row.value - "position",
        )
        invalid.forEach { value -> assertThrows(IllegalArgumentException::class.java) { LocalEntity(LocalCollection.ANIME_LOCAL, JsonObject(value)) } }
        assertThrows(IllegalArgumentException::class.java) { legacyLocalRow("activity") { put("day", 0); put("count", "3") } }
        assertThrows(IllegalArgumentException::class.java) { legacyLocalRow("remote-score", 42) { put("score", JsonNull); put("position", 0) } }
        assertThrows(IllegalArgumentException::class.java) { legacyLocalRow("remote-status", 42) { put("status", JsonNull); put("position", 0) } }
        assertThrows(IllegalArgumentException::class.java) { legacyLocalRow("unit", 42) {
            put("unitId", "legacy-episode:01"); put("watched", false); put("unwatched", false); put("resumeKey", JsonNull)
        } }
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding); put(row); assertTrue(outbox(true).isEmpty()) }
        val before = database.changes.value
        try { database.transaction("profile", MutationOrigin.REMOTE, binding) { put(row) }; fail("Remote local metadata write accepted") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, database.changes.value)
        database.transaction("other") { assertTrue(animeLocalRows(null).isEmpty()) }
        database.transaction("profile") { assertThrows(IllegalStateException::class.java) { legacyLibraryState() } }
    }

    private suspend fun schemaNine() {
        database.importLegacyProfile("profile", source())
        val old = database.transaction("profile") { entities(LocalCollection.PROGRESS) }.map { row ->
            val number = row.value.getValue("displayOrdinal").jsonPrimitive.content.toDouble()
            val completed = history.isEpisodeWatched(number)
            JsonObject((if (completed) row.value - setOf("positionMs", "durationMs") else row.value) + ("completed" to JsonPrimitive(completed)))
        }
        for (payload in old) {
            val row = LocalEntity(LocalCollection.PROGRESS, payload)
            database.writableDatabase.update("unit_progress", ContentValues().apply { put("payload", payload.toString()) },
                "profile_id=? AND entity_key=?", arrayOf("profile", row.key))
        }
        database.writableDatabase.apply {
            execSQL("DROP TABLE anime_local")
            delete("migration_state", "name=?", arrayOf(LEGACY_RICH_MIGRATION))
            execSQL("DROP TABLE tracker_work_review")
            version = 9
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
    }

    @Test fun schemaNineCompletionRequiresVerifiedRichUpgradeAndPreservesOriginalDigest() = runBlocking<Unit> {
        schemaNine()
        val digest = database.transaction("profile") {
            assertTrue(migrationComplete(LEGACY_MIGRATION)); assertFalse(migrationComplete(LEGACY_RICH_MIGRATION))
            assertTrue(animeLocalRows(null).isEmpty())
            assertThrows(IllegalStateException::class.java) { legacyLibraryState() }
            migrationSourceSha256(LEGACY_MIGRATION)
        }
        try { database.importLegacyProfile("profile", source().copy(sections = source().sections + ("pending_saved_sync" to "[42]"))); fail("Changed recovery accepted") }
        catch (_: IllegalArgumentException) { }
        val originalSettings = database.transaction("profile") { legacySection("portable_settings") }
        assertTrue(database.importLegacyProfile("profile", source().copy(portableSettings = JsonObject(source().portableSettings.toSortedMap()))))
        database.transaction("profile") {
            assertEquals(originalSettings, legacySection("portable_settings"))
            assertEquals(digest, migrationSourceSha256(LEGACY_MIGRATION)); assertEquals(digest, migrationSourceSha256(LEGACY_RICH_MIGRATION))
            assertRich(legacyLibraryState()); assertTrue(outbox(true).isEmpty())
        }
        assertFalse(database.importLegacyProfile("profile", source()))
    }

    @Test fun richUpgradePreservesExistingListAndMemberOrderWithTheirTimestamps() = runBlocking<Unit> {
        schemaNine()
        database.transaction("profile") {
            for (list in entities(LocalCollection.LIST)) put(LocalEntity(list.collection, JsonObject(list.value + buildJsonObject {
                put("position", if (list.value["name"] == JsonPrimitive("Later")) 1 else 0); put("updatedAt", 100)
            })))
            val parent = entities(LocalCollection.LIST).single { it.value["name"] == JsonPrimitive("Later") }
            for (member in entities(LocalCollection.LIST_MEMBER).filter { it.parentId == parent.key }) {
                put(LocalEntity(member.collection, JsonObject(member.value + buildJsonObject {
                    put("position", 1 - member.value.getValue("position").jsonPrimitive.int); put("updatedAt", 100)
                })))
            }
        }
        val ordered = database.transaction("profile") { entities(LocalCollection.LIST) + entities(LocalCollection.LIST_MEMBER) }
        assertTrue(database.importLegacyProfile("profile", source()))
        database.transaction("profile") {
            assertEquals(ordered.toSet(), (entities(LocalCollection.LIST) + entities(LocalCollection.LIST_MEMBER)).toSet())
            assertEquals(listOf(lists.last(), lists.first().copy(entries = lists.first().entries.reversed())), legacyLibraryState().customLists)
        }
    }

    @Test fun richUpgradeCannotOverwriteLaterProgressAndRollsBackEarlierEnrichment() = runBlocking<Unit> {
        schemaNine()
        database.transaction("profile", MutationOrigin.MIGRATION) {
            val current = entities(LocalCollection.PROGRESS).single { it.value["unitId"] == JsonPrimitive("legacy-episode:3.5") }
            put(LocalEntity(LocalCollection.PROGRESS, JsonObject(current.value + ("positionMs" to JsonPrimitive(999)))))
        }
        val before = database.transaction("profile") { entities(LocalCollection.PROGRESS).toSet() }
        val revision = database.changes.value
        try { database.importLegacyProfile("profile", source()); fail("Later clock overwritten") }
        catch (_: IllegalArgumentException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            assertEquals(before, entities(LocalCollection.PROGRESS).toSet()); assertTrue(animeLocalRows(null).isEmpty())
            assertFalse(migrationComplete(LEGACY_RICH_MIGRATION)); assertNotNull(legacySection("history"))
        }
        val removed = before.single { it.value["unitId"] == JsonPrimitive("legacy-episode:3.5") }
        database.transaction("profile") { remove(LocalCollection.PROGRESS, removed.key) }
        try { database.importLegacyProfile("profile", source()); fail("Deleted clock resurrected") }
        catch (_: IllegalArgumentException) { }
        database.transaction("profile") {
            assertEquals(before - removed, entities(LocalCollection.PROGRESS).toSet()); assertTrue(animeLocalRows(null).isEmpty())
            assertFalse(migrationComplete(LEGACY_RICH_MIGRATION))
        }
    }
}

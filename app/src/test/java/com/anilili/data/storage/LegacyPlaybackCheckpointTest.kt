package com.anilili.data.storage

import android.app.Application
import android.database.sqlite.SQLiteDatabase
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
class LegacyPlaybackCheckpointTest {
    private lateinit var database: MediaDatabase
    private val name = "checkpoint.db"
    private val ref = legacyAndroidAnimeRef(42)
    private val libraryKey = "ANIME:${ref.mediaKey}"
    private val history = HistoryEntry(42, "Current title", null, 2.0, "Current episode", "chosen-provider", "DUB",
        1000, 10_000, 100, setOf(1.0), true, mapOf("2" to EpisodeResume(1000, 10_000)))
    private fun source(row: HistoryEntry = history) = LegacyMediaSnapshot(mapOf(
        "history" to storageJson.encodeToString(listOf(row)),
        "watchlist" to storageJson.encodeToString(listOf(WatchlistEntry(42, "Saved", null, addedAt = 50), WatchlistEntry(77, "Other", null))),
    ))
    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        context.getDatabasePath(name).parentFile!!.mkdirs()
        database = MediaDatabase(context, name)
        IncognitoMode.init(context); assertTrue(IncognitoMode.set(false))
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); RuntimeEnvironment.getApplication().deleteDatabase(name) }
    private suspend fun checkpoint(account: AccountScope, episode: Double = 2.0, position: Long = 2000, duration: Long = 10_000,
        privateSession: Boolean = false) = database.transaction(account.profileId) {
        checkpointLegacyEpisode(account, 42, episode, position, duration, privateSession)
    }
    private suspend fun snapshot() = database.transaction("profile") {
        Triple(LocalCollection.entries.associateWith { entities(it) }, outbox(true), animeResumeRows(ref).map { it.key })
    }

    @Test fun targetClockChangesWithoutMovingContinueOrReplacingAliasesAndUnrelatedState() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        val preferred = ref.copy(aliases = ref.aliases + MediaAlias("mal:anime", JsonPrimitive(900), true, IdentityProvenance("fixture")))
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.LIBRARY, libraryKey))
            put(LocalEntity(row.collection, JsonObject(row.value + ("ref" to storageJson.encodeToJsonElement(preferred)))))
        }
        val revision = database.changes.value
        assertTrue(checkpoint(account))
        assertEquals(revision + 1, database.changes.value)
        assertTrue(checkpoint(account, episode = 1.5, position = 123, duration = 456))
        database.transaction("profile") {
            val state = legacyLibraryState()
            val current = state.history.single()
            assertEquals(2.0, current.episodeNumber, 0.0); assertEquals(2000L, current.positionMs)
            assertEquals(EpisodeResume(123, 456), current.resumeFor(1.5)); assertFalse(current.fromRemote)
            assertEquals("chosen-provider", current.provider); assertEquals("DUB", current.category)
            assertEquals(listOf(42, 77), state.watchlist.map { it.anilistId })
            assertEquals(preferred, entity(LocalCollection.LIBRARY, libraryKey)!!.ref)
        }
        val before = snapshot(); val sameRevision = database.changes.value
        assertFalse(checkpoint(account, episode = 1.5, position = 123, duration = 456))
        assertEquals(before, snapshot()); assertEquals(sameRevision, database.changes.value)
        assertTrue(checkpoint(account, position = 0))
        database.transaction("profile") {
            assertNull(legacyLibraryState().history.single().resumeFor(2.0))
            assertEquals(0L, entity(LocalCollection.PROGRESS, "$libraryKey:unit:legacy-episode:2")!!.value.getValue("positionMs").jsonPrimitive.long)
            assertFalse(animeResumeRows(ref).any { it.value["unitId"] == JsonPrimitive("legacy-episode:2") })
        }
    }

    @Test fun numericResumeCapKeepsEveryCanonicalClockAndCappedNoopPublishesNoRevision() = runBlocking<Unit> {
        val row = history.copy(episodeNumber = 30.0, positionMs = 5, watchedEpisodes = emptySet(),
            resumePoints = (1..26).associate { it.toString() to EpisodeResume(it * 100L, 100_000) })
        database.importLegacyProfile("profile", source(row))
        val account = database.accountScope("profile")
        assertTrue(checkpoint(account, episode = 27.0, position = 2700, duration = 100_000))
        database.transaction("profile") {
            assertEquals((27 downTo 4).map(Int::toString), animeResumeRows(ref).map { it.value.getValue("resumeKey").jsonPrimitive.content })
            assertEquals(24, legacyLibraryState().history.single().resumePoints.size)
            assertEquals(30.0, legacyLibraryState().history.single().episodeNumber, 0.0)
            for (number in 1..3) assertEquals(number * 100L,
                entity(LocalCollection.PROGRESS, "$libraryKey:unit:legacy-episode:$number")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
        assertTrue(checkpoint(account, episode = 0.5, position = 12, duration = 100))
        val before = snapshot(); val revision = database.changes.value
        assertFalse(checkpoint(account, episode = 0.5, position = 12, duration = 100))
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        database.transaction("profile") {
            assertEquals(24, animeResumeRows(ref).size)
            assertNull(legacyLibraryState().history.single().resumeFor(0.5))
            assertEquals(12L, entity(LocalCollection.PROGRESS, "$libraryKey:unit:legacy-episode:0.5")!!.value.getValue("positionMs").jsonPrimitive.long)
        }
    }

    @Test fun inferredOrExplicitWatchedClocksStaySpentButFractionalAndUnwatchedCorrectionsRemainWritable() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source(history.copy(inferredWatchedBefore = 10.0, unwatchedEpisodes = setOf(2.0))))
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        assertFalse(checkpoint(account, episode = 1.0)); assertFalse(checkpoint(account, episode = 3.0))
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        assertTrue(checkpoint(account)); assertTrue(checkpoint(account, episode = 3.5))
        database.transaction("profile") {
            val current = legacyLibraryState().history.single()
            assertFalse(current.isEpisodeWatched(2.0)); assertEquals(EpisodeResume(2000, 10_000), current.resumeFor(2.0))
            assertEquals(EpisodeResume(2000, 10_000), current.resumeFor(3.5))
        }
    }

    @Test fun privacyStaleScopesAndInvalidMeasurementsCannotChangeData() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        assertFalse(checkpoint(account, privateSession = true))
        assertTrue(IncognitoMode.set(true)); assertFalse(checkpoint(account)); assertTrue(IncognitoMode.set(false))
        for ((position, duration) in listOf(-1L to 100L, 10L to -1L, Long.MAX_VALUE to 100L)) {
            try { checkpoint(account, position = position, duration = duration); fail("Invalid measurement accepted") } catch (_: IllegalArgumentException) { }
        }
        try { checkpoint(account, episode = 1.0, position = Long.MAX_VALUE); fail("Watched guard hid invalid input") } catch (_: IllegalArgumentException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
        val binding = CloudBinding("account", "remote")
        database.transaction("profile") { activateBinding(binding) }
        val boundRevision = database.changes.value
        try { checkpoint(account); fail("Stale scope accepted") } catch (_: StaleAccountScopeException) { }
        val current = database.accountScope("profile")
        for (origin in listOf(MutationOrigin.REMOTE, MutationOrigin.MIGRATION)) {
            try { database.transaction("profile", origin, binding) {
                checkpointLegacyEpisode(current, 42, 2.0, 2000, 10_000, false)
            }; fail("Nonlocal checkpoint accepted") } catch (_: IllegalStateException) { }
        }
        assertEquals(boundRevision, database.changes.value)
    }

    @Test fun incompleteHistoryCannotBeReportedAsASuccessfulCheckpoint() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val account = database.accountScope("profile")
        database.transaction("profile") {
            val row = requireNotNull(entity(LocalCollection.LIBRARY, libraryKey))
            put(LocalEntity(row.collection, JsonObject(row.value - "currentUnitId")))
        }
        val before = snapshot(); val revision = database.changes.value
        try { checkpoint(account); fail("Missing history context accepted") } catch (_: IllegalStateException) { }
        assertEquals(before, snapshot()); assertEquals(revision, database.changes.value)
    }

    @Test fun derivedIndexPayloadClockAndBoundOutboxRollBackTogether() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val rows = database.transaction("profile") { LocalCollection.entries.flatMap { entities(it) } }
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); rows.forEach { put(it) }; claimOutbox() }
        val account = database.accountScope("profile")
        val before = snapshot(); val revision = database.changes.value
        try { database.transaction("profile") {
            assertTrue(checkpointLegacyEpisode(account, 42, 1.5, 123, 456, false)); throw IOException("fixture interruption")
        }; fail("Interrupted checkpoint committed") } catch (_: IOException) { }
        assertEquals(revision, database.changes.value)
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        assertEquals(before, snapshot())
        assertTrue(checkpoint(account, episode = 1.5, position = 123, duration = 456))
        database.transaction("profile") {
            assertTrue(outbox(true).containsAll(before.second)); assertTrue(outbox(true).any { !it.sent })
            assertTrue(outbox(true).all { it.collection.portable })
        }
    }

    private suspend fun schemaTen() {
        val rows = database.transaction("profile") { animeLocalRows(null) }
        database.writableDatabase.apply {
            execSQL("DROP TABLE anime_local")
            execSQL("CREATE TABLE anime_local (profile_id TEXT NOT NULL,scope TEXT NOT NULL,entity_key TEXT NOT NULL,kind TEXT,media_key TEXT,parent_id TEXT,payload TEXT NOT NULL,updated_at INTEGER NOT NULL,PRIMARY KEY(profile_id,scope,entity_key),FOREIGN KEY(profile_id,scope,parent_id) REFERENCES custom_lists(profile_id,scope,entity_key) ON DELETE CASCADE)")
            execSQL("CREATE INDEX anime_local_media ON anime_local(profile_id,scope,kind,media_key)")
            for (row in rows) execSQL("INSERT INTO anime_local VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any?>("profile", "guest", row.key, row.ref?.kind?.name, row.ref?.mediaKey, row.parentId, row.value.toString(), 1L))
            execSQL("DROP TABLE tracker_work_review")
            version = 10
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
    }

    @Test fun actualSchemaTenPayloadsBackfillTheIndexWithoutChangingLibraryOrRecovery() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source(history.copy(resumePoints = mapOf("2" to EpisodeResume(1000, 10_000), "10" to EpisodeResume(10, 100)))))
        val before = database.transaction("profile") { legacyLibraryState() }
        val rows = database.transaction("profile") { animeLocalRows(null) }
        schemaTen()
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        database.transaction("profile") {
            assertEquals(before, legacyLibraryState()); assertEquals(rows.toSet(), animeLocalRows(null).toSet())
            assertEquals(listOf("10", "2"), animeResumeRows(ref).map { it.value.getValue("resumeKey").jsonPrimitive.content })
            assertNotNull(legacySection("history")); assertTrue(migrationComplete(LEGACY_RICH_MIGRATION))
        }
        database.readableDatabase.rawQuery("EXPLAIN QUERY PLAN SELECT payload FROM anime_local WHERE profile_id=? AND scope=? AND kind=? AND media_key=? AND resume_ordinal IS NOT NULL ORDER BY resume_ordinal DESC,entity_key LIMIT 24",
            arrayOf("profile", "guest", ref.kind.name, ref.mediaKey)).use {
            assertTrue(it.moveToFirst()); assertTrue(it.getString(3).contains("anime_local_resume"))
        }
    }

    @Test fun failedBackfillKeepsTheOriginalVersionPayloadAndSchemaForRecovery() = runBlocking<Unit> {
        database.importLegacyProfile("profile", source())
        val original = database.transaction("profile") { requireNotNull(entity(LocalCollection.ANIME_LOCAL, "unit:42:legacy-episode:2")) }
        schemaTen()
        val path = RuntimeEnvironment.getApplication().getDatabasePath(name).path
        val malformed = JsonObject(original.value + ("resumeKey" to JsonPrimitive("not-a-number"))).toString()
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("UPDATE anime_local SET payload=? WHERE entity_key=?", arrayOf(malformed, original.key))
        }
        try { database.readableDatabase; fail("Invalid backfill completed") } catch (_: IllegalArgumentException) { }
        database.close()
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(10, raw.version)
            raw.rawQuery("PRAGMA table_info(anime_local)", null).use { cursor ->
                while (cursor.moveToNext()) assertNotEquals("resume_ordinal", cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            raw.rawQuery("SELECT payload FROM anime_local WHERE entity_key=?", arrayOf(original.key)).use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(malformed, cursor.getString(0))
            }
        }
    }
}

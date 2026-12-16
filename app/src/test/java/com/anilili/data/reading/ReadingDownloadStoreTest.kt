package com.anilili.data.reading

import android.app.Application
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class ReadingDownloadStoreTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: ReadingDownloadStore
    private fun ref(kind: MediaKind = MediaKind.MANGA, source: String = "source"): MediaRef {
        val bound = MediaSourceRef("quickjs", "repository", source, "title", IdentityProvenance("fixture"))
        return MediaRef(kind, bound.mediaKey(kind), emptyList(), sourceRef = bound)
    }
    private fun record(index: Int = 1, status: ReadingDownloadStatus = ReadingDownloadStatus.QUEUED, kind: MediaKind = MediaKind.MANGA) =
        ReadingDownload(index.toString(16).padStart(64, '0'), ref(kind), "chapter-$index", "a".repeat(64), "Series", "Chapter $index", status,
            index.toString(16).padStart(32, '0'), index.toLong(), sourceOrdinal = "1.5", pageCount = if (kind == MediaKind.NOVEL) 0 else 40,
            pagesDone = if (kind == MediaKind.NOVEL) 0 else if (status == ReadingDownloadStatus.DONE) 40 else 10, bytes = 1234,
            artifactSha256 = if (status == ReadingDownloadStatus.DONE) "b".repeat(64) else null)

    @Before fun start() { context.deleteDatabase("reading-downloads.db"); database = MediaDatabase(context, "reading-downloads.db"); store = ReadingDownloadStore(database) }
    @After fun stop() { database.close() }

    @Test fun resumeLookupKeepsExactUnitsKindsSourcesAccountsAndAmbiguousCopiesSeparate() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = record(1, ReadingDownloadStatus.DONE).copy(isAdult = false)
        val anotherUnit = record(2, ReadingDownloadStatus.DONE)
        val anotherKind = record(3, ReadingDownloadStatus.DONE, MediaKind.COMIC).copy(unitId = first.unitId)
        val anotherSource = record(4, ReadingDownloadStatus.DONE).copy(ref = ref(source = "other"), unitId = first.unitId)
        val unfinished = record(5).copy(unitId = first.unitId)
        store.putMany(account, listOf(first, anotherUnit, anotherKind, anotherSource, unfinished))
        assertEquals(listOf(first), store.forUnit(account, first.ref, first.unitId, true))
        assertTrue(store.forUnit(account, first.ref, "1.5", false).isEmpty())
        assertTrue(store.forUnit(database.accountScope("other-profile"), first.ref, first.unitId, false).isEmpty())
        val matureCopy = record(6, ReadingDownloadStatus.DONE).copy(unitId = first.unitId, isAdult = true)
        store.putMany(account, listOf(matureCopy))
        assertEquals(listOf(first), store.forUnit(account, first.ref, first.unitId, true))
        assertEquals(2, store.forUnit(account, first.ref, first.unitId, false).size)
        store.putMany(account, listOf(record(7, ReadingDownloadStatus.DONE).copy(unitId = first.unitId)))
        assertEquals(2, store.forUnit(account, first.ref, first.unitId, false).size)
        database.close(); database = MediaDatabase(context, "reading-downloads.db"); store = ReadingDownloadStore(database)
        assertEquals(2, store.forUnit(account, first.ref, first.unitId, false).size)
        database.transaction("profile") { activateBinding(CloudBinding("new-account", "remote")) }
        try { store.forUnit(account, first.ref, first.unitId, false); fail("Stale account read a chapter") } catch (_: StaleAccountScopeException) { }
        assertTrue(store.forUnit(database.accountScope("profile"), first.ref, first.unitId, false).isEmpty())
    }

    @Test fun batchedLookupAndOfflineSiblingsKeepMediaGroupAccountAndMaturitySeparate() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val rows = List(1201) { index -> record(index + 1, ReadingDownloadStatus.DONE).copy(
            groupId = if (index % 2 == 0) "c".repeat(64) else "d".repeat(64), isAdult = index == 0) }
        val otherSource = record(1300, ReadingDownloadStatus.DONE).copy(ref = ref(source = "other"), groupId = "c".repeat(64))
        val older = record(1400, ReadingDownloadStatus.DONE)
        store.putMany(account, rows + otherSource + older)
        assertEquals(1201, store.getMany(account, rows.map { it.id } + rows.take(3).map { it.id } + "f".repeat(64)).size)
        assertTrue(store.getMany(database.accountScope("other-profile"), rows.map { it.id }).isEmpty())
        assertEquals(601, store.siblings(account, rows[2], false).size)
        assertEquals(600, store.siblings(account, rows[2], true).size)
        assertTrue(store.siblings(account, rows[0], true).isEmpty())
        assertEquals(listOf(older), store.siblings(account, older, false))
        assertEquals(listOf(otherSource), store.siblings(account, otherSource, false))
        assertTrue(store.siblings(account, record(1500), false).isEmpty())
        database.transaction("profile") { assertTrue(outbox().isEmpty()) }
    }

    @Test fun typedRecordsRoundTripWithFractionalOrdinalsAndCorrectProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val rows = ReadingDownloadStatus.entries.mapIndexed { index, status -> record(index + 1, status) } + record(5, ReadingDownloadStatus.DONE, MediaKind.NOVEL)
        val revision = database.changes.value
        store.putMany(account, rows)
        assertEquals(revision + 1, database.changes.value)
        assertEquals(5L, store.count(account))
        assertEquals(rows[1], store.get(account, rows[1].id))
        assertEquals(.25, rows[1].progress, 0.0); assertTrue(rows[1].isActive)
        assertEquals(1.0, rows[2].progress, 0.0); assertFalse(rows[2].isActive)
        assertEquals(0.0, record(kind = MediaKind.NOVEL).progress, 0.0)
        assertEquals(1.0, rows.last().progress, 0.0)
        database.close(); database = MediaDatabase(context, "reading-downloads.db"); store = ReadingDownloadStore(database)
        assertEquals(rows.last(), store.get(account, rows.last().id))
        assertEquals("ReadingDownload", rows.last().toString())
    }

    @Test fun originConfigurationAndLocatorKeepTheDownloadKeyStableAcrossRawChapterIdChanges() {
        fun unit(id: String, locator: String = "https://source.example/chapter", source: String = "source", group: String? = null,
            configuration: String = "c".repeat(64)) = SourceMediaUnit("profile", configuration, ref(source = source), id, locator,
                "Chapter", "1.5", null, group, null, null, null, null, null)
        val original = readingDownloadId("a".repeat(64), unit("old-id"))
        assertEquals(original, readingDownloadId("a".repeat(64), unit("new-id")))
        for (other in listOf(unit("new-id", locator = "https://source.example/other"), unit("new-id", source = "other"),
            unit("new-id", group = "Other group"), unit("new-id", configuration = "d".repeat(64))))
            assertNotEquals(original, readingDownloadId("a".repeat(64), other))
        assertNotEquals(original, readingDownloadId("b".repeat(64), unit("old-id")))
        assertTrue(READING_DOWNLOAD_HASH.matches(original))
    }

    @Test fun indexedPagesUseCreationOrderAndStatusCountsWithoutMixingProfilesOrAccounts() = runBlocking<Unit> {
        val guest = database.accountScope("profile")
        store.putMany(guest, (1..205).map { record(it, if (it % 2 == 0) ReadingDownloadStatus.DONE else ReadingDownloadStatus.FAILED) })
        assertEquals(listOf(205L, 204L, 203L), store.page(guest, limit = 3).map { it.createdAt })
        assertEquals(listOf(202L, 201L, 200L), store.page(guest, offset = 3, limit = 3).map { it.createdAt })
        assertEquals(102L, store.count(guest, status = ReadingDownloadStatus.DONE))
        assertEquals(0L, store.count(guest, kind = MediaKind.NOVEL))
        assertEquals(0L, store.count(database.accountScope("other-profile")))
        database.transaction("profile") { activateBinding(CloudBinding("account1", "remote1")) }
        val account = database.accountScope("profile")
        assertEquals(0L, store.count(account))
        try { store.putMany(guest, listOf(record(999))); fail("Retired account wrote downloads") } catch (_: StaleAccountScopeException) { }
        store.putMany(account, listOf(record(999)))
        database.transaction("profile") { assertTrue(outbox().isEmpty()) }
    }

    @Test fun failedBatchRollsBackAndDownloadRemovalLeavesReadingProgressIntact() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val first = record(1)
        database.writableDatabase.execSQL("CREATE TRIGGER reject_download BEFORE INSERT ON reading_downloads WHEN NEW.entity_key='${record(2).id}' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        val revision = database.changes.value
        try { store.putMany(account, listOf(first, record(2))); fail("Database rejection ignored") } catch (_: android.database.SQLException) { }
        assertEquals(0L, store.count(account)); assertEquals(revision, database.changes.value)
        database.writableDatabase.execSQL("DROP TRIGGER reject_download")
        store.putMany(account, listOf(first))
        val progress = ReadingProgressStore(database)
        progress.save("profile", first.ref, first.unitId, 5, 40, privateSession = false, account = account)
        store.remove(account, first.id)
        assertNull(store.get(account, first.id)); assertEquals(5, progress.get("profile", first.ref, first.unitId)!!.position)
    }

    @Test fun maturityFilteringKeepsPageAndCountInAgreementWithoutDeletingSavedMetadata() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        store.putMany(account, listOf(record(1), record(2).copy(isAdult = true), record(3).copy(isAdult = false)))
        assertEquals(3L, store.count(account))
        assertEquals(2L, store.count(account, hideAdult = true))
        assertEquals(listOf(record(3).id, record(1).id), store.page(account, hideAdult = true).map { it.id })
        assertTrue(store.get(account, record(2).id)!!.isAdult == true)
    }

    @Test fun recoveryOnlyRetiresInterruptedRowsAndPreservesCompletedFailedAndPartialData() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val queued = record(1)
        val downloading = record(2, ReadingDownloadStatus.DOWNLOADING)
        val done = record(3, ReadingDownloadStatus.DONE)
        val failed = record(4, ReadingDownloadStatus.FAILED).copy(failure = ReadingDownloadFailure.BLOCKED)
        store.putMany(account, listOf(queued, downloading, done, failed))
        val recovered = store.recoverInterruptedBatch(account)
        assertEquals(setOf(queued.id, downloading.id), recovered.map { it.id }.toSet())
        assertTrue(recovered.all { it.status == ReadingDownloadStatus.FAILED && it.failure == null && it.pagesDone == 10 && it.bytes == 1234L })
        assertEquals(done, store.get(account, done.id)); assertEquals(failed, store.get(account, failed.id))
        assertTrue(store.recoverInterruptedBatch(account).isEmpty())
    }

    @Test fun recoveryAndQueryLimitsStayBoundedForLargeQueues() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        store.putMany(account, (1..501).map { record(it) })
        assertEquals(500, store.recoverInterruptedBatch(account).size)
        assertEquals(1L, store.count(account, status = ReadingDownloadStatus.QUEUED))
        assertEquals(1, store.recoverInterruptedBatch(account).size)
        for ((offset, limit) in listOf(-1 to 10, 0 to 0, 0 to 1001)) {
            try { store.page(account, offset, limit); fail("Unbounded page accepted") } catch (_: IllegalArgumentException) { }
        }
        try { store.putMany(account, java.util.Collections.nCopies(20_001, record())); fail("Unbounded batch accepted") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun schemaFourUpgradePreservesBindingsAndReadingRowsWhileAddingTheSeparateDownloadTable() = runBlocking<Unit> {
        val binding = CloudBinding("account1", "remote1")
        database.transaction("profile") { activateBinding(binding) }
        val account = database.accountScope("profile")
        ReadingProgressStore(database).save("profile", ref(), "chapter", 5, 40, privateSession = false, account = account)
        // Schema4 differs only by the absence of this new collection and its indexes.
        database.writableDatabase.execSQL("DROP TABLE reading_downloads")
        database.writableDatabase.execSQL("DROP TABLE source_bindings")
        database.writableDatabase.execSQL("DROP TABLE anime_local")
        database.writableDatabase.execSQL("DROP TABLE tracker_work_review")
        database.writableDatabase.version = 4
        database.close(); database = MediaDatabase(context, "reading-downloads.db"); store = ReadingDownloadStore(database)
        assertEquals(account, database.accountScope("profile"))
        assertEquals(5, ReadingProgressStore(database).get("profile", ref(), "chapter")!!.position)
        store.putMany(account, listOf(record()))
        assertEquals(1L, store.count(account)); assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.writableDatabase.version)
    }

    @Test fun cleanupAttemptsAreAccountScopedAndNeverOverwriteDeletedOrReplacedRecords() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val row = record(status = ReadingDownloadStatus.DONE)
        store.putMany(account, listOf(row))
        val attempted = requireNotNull(store.updateCleanup(account, row, complete = false))
        assertTrue(attempted.cleanupPending); assertTrue(attempted.cleanupAttemptedAt > 0)
        assertTrue(store.pendingCleanup(database.accountScope("other-profile")).isEmpty())
        assertNull(store.updateCleanup(account, row, complete = true))
        val replacement = attempted.copy(title = "Replacement")
        store.putMany(account, listOf(replacement))
        assertNull(store.updateCleanup(account, attempted, complete = true))
        assertEquals(replacement, store.get(account, row.id))
        store.remove(account, row.id)
        assertNull(store.updateCleanup(account, replacement, complete = true))
        assertEquals(0L, store.count(account))
        store.putMany(account, listOf(row))
        val current = requireNotNull(store.updateCleanup(account, row, complete = false))
        assertFalse(requireNotNull(store.updateCleanup(account, current, complete = true)).cleanupPending)
        assertTrue(store.pendingCleanup(account).isEmpty())
        database.transaction("profile") { assertTrue(outbox().isEmpty()) }
    }

    @Test fun versionFiveDownloadsUpgradeWithPendingCleanupAndPreserveProgressAndBinding() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account1", "remote1")) }
        val account = database.accountScope("profile")
        val row = record(status = ReadingDownloadStatus.DONE)
        ReadingProgressStore(database).save("profile", ref(), "chapter", 5, 10, privateSession = false, account = account)
        store.putMany(account, listOf(row))
        val oldPayload = storageJson.encodeToJsonElement(row).jsonObject.let { JsonObject(it - "cleanupPending" - "cleanupAttemptedAt") }
        database.writableDatabase.apply {
            execSQL("CREATE TABLE reading_downloads_v5 (profile_id TEXT NOT NULL, scope TEXT NOT NULL, entity_key TEXT NOT NULL, kind TEXT, media_key TEXT, parent_id TEXT, payload TEXT NOT NULL, updated_at INTEGER NOT NULL, created_at INTEGER NOT NULL, download_status TEXT NOT NULL, is_adult INTEGER, PRIMARY KEY(profile_id, scope, entity_key))")
            execSQL("INSERT INTO reading_downloads_v5 SELECT profile_id, scope, entity_key, kind, media_key, parent_id, payload, updated_at, created_at, download_status, is_adult FROM reading_downloads")
            execSQL("DROP TABLE reading_downloads")
            execSQL("ALTER TABLE reading_downloads_v5 RENAME TO reading_downloads")
            execSQL("UPDATE reading_downloads SET payload=?", arrayOf(oldPayload.toString()))
            execSQL("CREATE INDEX reading_downloads_media ON reading_downloads(profile_id, scope, kind, media_key)")
            execSQL("CREATE INDEX reading_downloads_date ON reading_downloads(profile_id, scope, created_at DESC, entity_key)")
            execSQL("CREATE INDEX reading_downloads_status ON reading_downloads(profile_id, scope, download_status, kind)")
            execSQL("DROP TABLE source_bindings")
            execSQL("DROP TABLE anime_local")
            execSQL("DROP TABLE tracker_work_review")
            version = 5
        }
        database.close(); database = MediaDatabase(context, "reading-downloads.db"); store = ReadingDownloadStore(database)
        assertEquals(account, database.accountScope("profile"))
        assertEquals(row, store.get(account, row.id))
        assertEquals(listOf(row), store.pendingCleanup(account))
        assertEquals(5, ReadingProgressStore(database).get("profile", ref(), "chapter")!!.position)
        database.readableDatabase.rawQuery("EXPLAIN QUERY PLAN SELECT payload FROM reading_downloads WHERE profile_id=? AND scope=? AND download_status='done' AND cleanup_pending=1 ORDER BY cleanup_attempted_at, created_at, entity_key LIMIT 100", arrayOf("profile", account.binding!!.scope)).use {
            assertTrue(it.moveToFirst()); assertTrue(it.getString(3).contains("reading_downloads_cleanup"))
        }
        assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.readableDatabase.version)
    }

    @Test fun malformedModesCountersPathsCredentialsAndRemoteWritesAreRejected() = runBlocking<Unit> {
        val base = storageJson.encodeToJsonElement(record()).jsonObject
        for ((key, value) in listOf("pagesDone" to JsonPrimitive(99), "bytes" to JsonPrimitive(-1), "folderId" to JsonPrimitive("../escape"),
            "status" to JsonPrimitive("future"), "cleanupAttemptedAt" to JsonPrimitive(-1), "cleanupPending" to JsonPrimitive("yes"),
            "locator" to JsonPrimitive("https://private.example/token"), "headers" to buildJsonObject { put("Authorization", "private") })) {
            try { LocalEntity(LocalCollection.READING_DOWNLOAD, JsonObject(base + (key to value))); fail("Invalid field accepted: $key") } catch (_: IllegalArgumentException) { }
        }
        val unknownRef = base.getValue("ref").jsonObject.let { JsonObject(it + ("kind" to JsonPrimitive("AUDIOBOOK"))) }
        try { LocalEntity(LocalCollection.READING_DOWNLOAD, JsonObject(base + ("ref" to unknownRef))); fail("Unknown mode became manga") } catch (_: IllegalArgumentException) { }
        val entity = LocalEntity(LocalCollection.READING_DOWNLOAD, base)
        try { entity.portableValue(); fail("Local download exported") } catch (_: IllegalArgumentException) { }
        val binding = CloudBinding("account1", "remote1")
        database.transaction("profile") { activateBinding(binding) }
        try { database.transaction("profile", MutationOrigin.REMOTE, binding) { put(entity) }; fail("Remote download accepted") } catch (_: IllegalArgumentException) { }
    }
}

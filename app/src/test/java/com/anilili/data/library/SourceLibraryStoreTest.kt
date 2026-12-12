package com.anilili.data.library

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
import com.anilili.data.reading.ReadingProgressStore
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
class SourceLibraryStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var database: MediaDatabase
    private lateinit var store: SourceLibraryStore
    private val source = InstalledExtensionSource("a".repeat(64), "https://repository.example/", "quickjs:fixture",
        "Fixture", "1", 1, "b".repeat(64), 1, true, null)
    private fun item(kind: MediaKind = MediaKind.TV, adult: Boolean? = false, id: String = "42", title: String = "Fixture title"): SourceMediaItem {
        val bound = MediaSourceRef("quickjs", "origin-${extensionSha256(source.baseUrl.toByteArray())}", "fixture",
            extensionSha256(id.toByteArray()), IdentityProvenance("fixture"))
        val ref = MediaRef(kind, bound.mediaKey(kind), emptyList(), sourceRef = bound)
        return SourceMediaItem("profile", "c".repeat(64), ref, "https://provider.example/title/42?token=private-fixture",
            title, null, null, null, emptyList(), null, adult, null, null, null, null, null, emptyList())
    }
    @Before fun open() = runBlocking<Unit> {
        context.getDatabasePath("source-library.db").parentFile!!.mkdirs()
        database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        IncognitoMode.init(context); IncognitoMode.set(false)
    }
    @After fun close() = runBlocking<Unit> { IncognitoMode.set(false); database.close(); context.deleteDatabase("source-library.db") }
    private fun unit(item: SourceMediaItem, id: String = "unit-12.5") = SourceMediaUnit(item.profileId, item.configurationSha256,
        item.ref, id, "https://provider.example/chapter/private", "Chapter 12.5", "12.5", null, null, null, null, null, null, null)

    @Test fun realProgressAddsExactSourceHistoryAcrossKindsWithoutCreatingBookmarks() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        for (kind in MediaKind.entries) {
            val title = item(kind); val unit = unit(title)
            val history = store.prepareHistory(account, source, title, unit, false)!!
            assertNull(store.get(account, title.ref))
            if (kind in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV)) {
                VideoProgressStore(database).save(account, title.ref, unit.unitId, 0, 10_000, false, history = history)
                assertNull(store.get(account, title.ref))
                VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 10_000, false, history = history)
            } else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
            assertTrue(store.page(account, kind).entries.isEmpty())
            val row = store.page(account, kind, history = true).entries.single()
            assertFalse(row.saved); assertEquals(unit.unitId, row.unitId); assertNotNull(row.watchedAt)
            assertEquals(unit.unitId, store.open(account, title.ref)!!.unitId)
            store.save(account, source, title, "PAUSED"); store.remove(account, title.ref)
            assertEquals(unit.unitId, store.page(account, kind, history = true).entries.single().unitId)
        }
        database.transaction("profile") {
            assertEquals(6, entities(LocalCollection.SOURCE_BINDING).size)
            assertTrue(outbox().all { it.collection in setOf(LocalCollection.LIBRARY, LocalCollection.PROGRESS) })
            assertTrue(outbox().none { it.value.toString().contains("provider.example") || it.value.toString().contains("private-fixture") })
        }
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        assertEquals(6, store.page(account, history = true).entries.size)
        assertEquals("unit-12.5", store.open(account, item().ref)!!.unitId)
    }

    @Test fun historyFailureRollsBackReadingAndVideoPositionsBindingAndOutbox() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        database.writableDatabase.execSQL("CREATE TRIGGER reject_history BEFORE INSERT ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        for (kind in listOf(MediaKind.TV, MediaKind.MANGA, MediaKind.NOVEL)) {
            val title = item(kind); val unit = unit(title)
            val history = store.prepareHistory(account, source, title, unit, false)!!
            try {
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, false, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
                fail("Failed history committed a partial position")
            } catch (_: android.database.sqlite.SQLiteException) { }
            database.transaction("profile") {
                for (collection in listOf(LocalCollection.LIBRARY, LocalCollection.SOURCE_BINDING, LocalCollection.PROGRESS, LocalCollection.READING_POSITION))
                    assertTrue(entities(collection).isEmpty())
                assertTrue(outbox().isEmpty())
            }
        }
    }

    @Test fun automaticHistoryHonoursCapturedAndCurrentPrivacyAndExactUnitAndAccount() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        for (kind in listOf(MediaKind.TV, MediaKind.MANGA, MediaKind.NOVEL)) {
            val title = item(kind); val unit = unit(title)
            assertNull(store.prepareHistory(account, source, title, unit, true))
            val history = store.prepareHistory(account, source, title, unit, false)!!
            for (captured in listOf(false, true)) {
                IncognitoMode.set(!captured)
                assertNull(store.prepareHistory(account, source, title, unit, true))
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, captured, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, unit.unitId, 2, if (kind == MediaKind.NOVEL) 1000 else 10, captured, account = account, history = history)
            }
            IncognitoMode.set(false)
            try {
                if (kind == MediaKind.TV) VideoProgressStore(database).save(account, title.ref, "another-unit", 1234, 9999, false, history = history)
                else ReadingProgressStore(database).save("profile", title.ref, "another-unit", 2, if (kind == MediaKind.NOVEL) 1000 else 10, false, account = account, history = history)
                fail("History reassigned to another unit")
            } catch (_: IllegalArgumentException) { }
        }
        database.transaction("profile") {
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty()); assertTrue(entities(LocalCollection.PROGRESS).isEmpty())
            assertTrue(entities(LocalCollection.READING_POSITION).isEmpty()); assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
        }
        val title = item(); val unit = unit(title)
        val old = store.prepareHistory(account, source, title, unit, false)!!
        database.transaction("profile") { activateBinding(CloudBinding("new-account", "remote")) }
        try { VideoProgressStore(database).save(account, title.ref, unit.unitId, 1234, 9999, false, history = old); fail("Stale account wrote history") }
        catch (_: StaleAccountScopeException) { }
        try { VideoProgressStore(database).save(database.accountScope("profile"), title.ref, unit.unitId, 1234, 9999, false, history = old); fail("History moved to a new account") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun offlineHistoryKeepsAnExistingParentBindingAndRollsBackWithItsPosition() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        val title = item(MediaKind.MANGA); val unit = unit(title)
        store.save(account, source, title, "PAUSED")
        val binding = database.transaction("profile") { entities(LocalCollection.SOURCE_BINDING).single() }
        val record = ReadingDownload("d".repeat(64), title.ref, unit.unitId, source.ownerKey, title.title, unit.title,
            ReadingDownloadStatus.DONE, "e".repeat(32), 1L, pageCount = 2, pagesDone = 2, bytes = 42, artifactSha256 = "f".repeat(64), isAdult = false)
        val history = SourceHistoryWrite.offline(account, record, false)!!
        val progress = ReadingProgressStore(database)
        database.writableDatabase.execSQL("CREATE TRIGGER reject_offline_history BEFORE INSERT ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { progress.save("profile", title.ref, unit.unitId, 1, 2, false, account = account, history = history); fail("Partial offline history") }
        catch (_: android.database.sqlite.SQLiteException) { }
        assertNull(progress.get("profile", title.ref, unit.unitId))
        assertNull(store.get(account, title.ref)!!.watchedAt)
        database.writableDatabase.execSQL("DROP TRIGGER reject_offline_history")
        progress.save("profile", title.ref, unit.unitId, 1, 2, false, account = account, history = history)
        assertEquals("PAUSED", store.get(account, title.ref)!!.status)
        assertTrue(store.get(account, title.ref)!!.saved)
        assertEquals(title.locator, store.open(account, title.ref)!!.item.locator)
        database.transaction("profile") { assertEquals(binding, entities(LocalCollection.SOURCE_BINDING).single()) }
    }

    @Test fun metadataSyncAndPrivateSourceBindingStaySeparateAcrossKindsAndRestart() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        for (kind in MediaKind.entries) store.save(account, source, item(kind), "PLANNING")
        database.transaction("profile") {
            assertEquals(6, entities(LocalCollection.LIBRARY).size)
            assertEquals(6, entities(LocalCollection.SOURCE_BINDING).size)
            assertTrue(entities(LocalCollection.SOURCE_BINDING).all { !it.value.toString().contains("private-fixture") })
            assertEquals(6, outbox().size)
            assertTrue(outbox().all { it.collection == LocalCollection.LIBRARY && !it.value.toString().contains("provider.example") })
        }
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        val saved = store.open(account, item().ref)!!
        assertEquals(source.ownerKey, saved.ownerKey)
        assertEquals(item().locator, saved.item.locator)
        assertEquals("c".repeat(64), saved.item.configurationSha256)
        assertEquals(1, store.page(account, MediaKind.TV).entries.size)
        for ((offset, limit) in listOf(-1 to 1, 0 to 0, 0 to 1001)) {
            try { store.page(account, offset = offset, limit = limit); fail("Unbounded page accepted") } catch (_: IllegalArgumentException) { }
        }
        assertNull(store.get(database.accountScope("other-profile"), item().ref))
        database.transaction("profile") { activateBinding(CloudBinding("other-account", "remote"), replaceExisting = true) }
        assertNull(store.open(database.accountScope("profile"), item().ref))
        try { store.open(account, item().ref); fail("Stale account accepted") } catch (_: StaleAccountScopeException) { }
    }

    @Test fun failedMetadataCommitRollsBackTheBindingAndOutboxTogether() = runBlocking<Unit> {
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")) }
        val account = database.accountScope("profile")
        database.writableDatabase.execSQL("CREATE TRIGGER reject_library BEFORE INSERT ON library_items BEGIN SELECT RAISE(ABORT,'fixture'); END")
        try { store.save(account, source, item(), "CURRENT"); fail("Rejected metadata committed") } catch (_: android.database.sqlite.SQLiteException) { }
        database.transaction("profile") {
            assertTrue(entities(LocalCollection.LIBRARY).isEmpty())
            assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            assertTrue(outbox().isEmpty())
        }
    }

    @Test fun explicitPrivateEditsAgeFiltersAndBookmarkRemovalPreserveIndependentProgress() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        IncognitoMode.set(true)
        store.save(account, source, item(), "CURRENT")
        assertEquals("CURRENT", store.page(account).entries.single().status)
        store.remove(account, item().ref)
        IncognitoMode.set(false)
        assertTrue(store.page(account).entries.isEmpty())
        store.save(account, source, item(adult = null), "CURRENT")
        assertTrue(store.page(account).entries.isEmpty())
        assertEquals(1, store.page(account, hideAdult = false).entries.size)
        store.save(account, source, item(), "PAUSED")
        VideoProgressStore(database).save(account, item().ref, "unit", 1234, 9999, false)
        store.remove(account, item().ref)
        assertTrue(store.page(account).entries.isEmpty())
        assertFalse(store.get(account, item().ref)!!.saved)
        assertEquals(1234L, VideoProgressStore(database).get(account, item().ref, "unit")!!.positionMs)
        assertEquals(source.ownerKey, store.open(account, item().ref)!!.ownerKey)
        try { store.save(account, source.copy(baseUrl = "https://other.example/"), item(), "CURRENT"); fail("Source transferred") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun schemaSixUpgradeAddsOnlyBindingsAndRetainsLibraryProgressAndOutbox() = runBlocking<Unit> {
        val ref = item().ref
        val row = LocalEntity(LocalCollection.LIBRARY, buildJsonObject { put("ref", storageJson.encodeToJsonElement(ref)); put("title", "Existing") })
        database.transaction("profile") { activateBinding(CloudBinding("account", "remote")); put(row) }
        val account = database.accountScope("profile")
        VideoProgressStore(database).save(account, ref, "unit", 1234, 9999, false)
        database.writableDatabase.execSQL("DROP TABLE source_bindings")
        database.writableDatabase.version = 6
        database.close(); database = MediaDatabase(context, "source-library.db"); store = SourceLibraryStore(context, database)
        assertEquals(7, database.readableDatabase.version)
        assertEquals(1234L, VideoProgressStore(database).get(account, ref, "unit")!!.positionMs)
        database.transaction("profile") {
            assertEquals(row, entity(LocalCollection.LIBRARY, row.key))
            assertTrue(entities(LocalCollection.SOURCE_BINDING).isEmpty())
            assertEquals(2, outbox().size)
        }
        store.save(account, source, item(), "CURRENT")
        assertEquals(source.ownerKey, store.open(account, ref)!!.ownerKey)
    }

    @Test fun anEncryptedBindingCannotBeReusedByAnotherAccountOrExportedAsAnOperation() = runBlocking<Unit> {
        val first = CloudBinding("account-one", "remote")
        database.transaction("profile") { activateBinding(first) }
        store.save(database.accountScope("profile"), source, item(), "CURRENT")
        val rows = database.transaction("profile") { entities(LocalCollection.LIBRARY).single() to entities(LocalCollection.SOURCE_BINDING).single() }
        try { rows.second.portableValue(); fail("Private binding exported") } catch (_: IllegalArgumentException) { }
        database.transaction("profile") {
            activateBinding(CloudBinding("account-two", "remote"), replaceExisting = true)
            put(rows.first); put(rows.second)
        }
        try { store.open(database.accountScope("profile"), item().ref); fail("Wrong AAD accepted") }
        catch (_: java.security.GeneralSecurityException) { }
        try {
            LocalEntity(LocalCollection.SOURCE_BINDING, buildJsonObject {
                put("ref", storageJson.encodeToJsonElement(item().ref)); put("payload", item().locator)
            })
            fail("Plain source URL stored")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun titleAndStatusSearchFindOlderRowsBeyondTheDisplayedPage() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        repeat(20) { store.save(account, source, item(id = "$it", title = "Other $it"), "CURRENT") }
        val target = item(id = "old", title = "CAFÉ CODE")
        store.save(account, source, target, "PAUSED")
        database.writableDatabase.execSQL("UPDATE library_items SET updated_at=0 WHERE media_key=?", arrayOf(target.ref.mediaKey))
        assertEquals(target.ref, store.page(account, limit = 1, query = "café", status = "PAUSED").entries.single().ref)
        assertTrue(store.page(account, limit = 1, query = "café", status = "CURRENT").entries.isEmpty())
        try { store.page(account, query = "x".repeat(257)); fail("Unbounded search accepted") } catch (_: IllegalArgumentException) { }
        try { store.page(account, status = "unknown"); fail("Unknown status accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun emptySearchBatchesRetainAForwardCursorWithoutReadingTheWholeLibrary() = runBlocking<Unit> {
        val account = database.accountScope("profile")
        database.transaction("profile") {
            repeat(1005) { index ->
                put(LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
                    put("ref", storageJson.encodeToJsonElement(item(id = "$index").ref))
                    put("title", "Other"); put("savedAt", 1L); put("isAdult", false)
                }))
            }
        }
        val first = store.page(account, limit = 1, query = "missing")
        assertTrue(first.entries.isEmpty()); assertEquals(1000, first.nextOffset)
        val last = store.page(account, offset = first.nextOffset!!, limit = 1, query = "missing")
        assertTrue(last.entries.isEmpty()); assertNull(last.nextOffset)
    }
}

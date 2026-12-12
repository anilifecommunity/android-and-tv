package com.anilili.data.library

import android.app.Application
import com.anilili.data.extensions.*
import com.anilili.data.model.*
import com.anilili.data.privacy.IncognitoMode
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

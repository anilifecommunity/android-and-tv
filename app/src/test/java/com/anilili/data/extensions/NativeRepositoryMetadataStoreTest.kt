package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteException
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.storage.*
import kotlinx.coroutines.runBlocking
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
class NativeRepositoryMetadataStoreTest {
    private lateinit var context: Context
    private lateinit var database: MediaDatabase
    private lateinit var registry: ExtensionRepositoryRegistry
    private val name = "native-repository-metadata.db"
    private val url = "https://repository.example/repo.json"
    private val list = "https://catalogue.example/plugins.json"
    private val now = 1_800_000_000L

    @Before fun open() {
        context = RuntimeEnvironment.getApplication(); context.deleteDatabase(name)
        database = MediaDatabase(context, name); registry = ExtensionRepositoryRegistry(database, clock = { now })
    }
    @After fun close() { database.close(); context.deleteDatabase(name) }
    private fun reopen() { database.close(); database = MediaDatabase(context, name); registry = ExtensionRepositoryRegistry(database, clock = { now }) }

    private suspend fun manifest(lists: List<String> = listOf(list), title: String = "Fixture") = CloudStreamRepositoryFormat.manifest(url,
        buildJsonObject { put("name", title); put("pluginLists", JsonArray(lists.map(::JsonPrimitive))) }.toString().toByteArray())
    private suspend fun add() = registry.addCloudStreamRepository(manifest(), 0)
    private suspend fun offers(repo: NativeRepositoryState, count: Int = 3, address: String = list): List<CloudStreamPluginOffer> =
        CloudStreamRepositoryFormat.plugins(repo.manifest, address, JsonArray((1..count).map { n -> buildJsonObject {
            put("internalName", "Fixture$n"); put("name", "Fixture${n.toString().padStart(4, '0')}")
            put("url", "https://download.example/fixture$n.cs3"); put("version", n)
        } }).toString().toByteArray())

    @Test fun nativeMetadataPersistsAndPagesWithoutCreatingInstallOrCloudAuthority() = runBlocking<Unit> {
        val before = database.changes.value; val libraryBefore = database.libraryChanges.value
        val repo = add(); val first = registry.cloudStreamList(repo, list)
        assertEquals(0L, first.revision)
        val source = offers(repo, 137)
        registry.cacheCloudStreamOffers(first, source)
        assertEquals(source.take(50).map { it.offerKey }, registry.cloudStreamOffers(url).map { it.offerKey })
        assertEquals(source.drop(50).take(50).map { it.offerKey }, registry.cloudStreamOffers(url, 50).map { it.offerKey })
        assertEquals(37, registry.cloudStreamOffers(url, 100).size)
        assertTrue(database.changes.value > before); assertEquals(libraryBefore, database.libraryChanges.value)
        assertTrue(registry.installedSources().isEmpty())
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
        reopen()
        val restored = registry.cloudStreamRepositories().single()
        assertEquals(repo.lifecycle, restored.lifecycle); assertEquals(repo.manifest.metadataSha256, restored.manifest.metadataSha256)
        assertEquals(1L, registry.cloudStreamList(restored, list).revision)
        assertEquals(137, (0..2).sumOf { registry.cloudStreamOffers(url, it * 50).size })
    }

    @Test fun failedRefreshKeepsWorkingOffersAndMarksOnlyCurrentSnapshot() = runBlocking<Unit> {
        val repo = add(); registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), offers(repo))
        val before = registry.cloudStreamOffers(url).map { it.offerKey }
        registry.cloudStreamRefreshFailed(registry.cloudStreamList(repo, list))
        assertTrue(registry.cloudStreamList(repo, list).refreshFailed)
        registry.cloudStreamRefreshFailed(repo)
        assertTrue(registry.cloudStreamRepository(url)!!.refreshFailed)
        assertEquals(before, registry.cloudStreamOffers(url).map { it.offerKey })
        val updated = registry.refreshCloudStreamRepository(repo, manifest(title = "Updated"))
        assertFalse(updated.refreshFailed)
        assertTrue(runCatching { registry.cloudStreamRefreshFailed(repo) }.isFailure)
        assertEquals(before, registry.cloudStreamOffers(url).map { it.offerKey })
    }

    @Test fun concurrentOldListsAndRemovedRepositoriesCannotPublishStaleOffers() = runBlocking<Unit> {
        val repo = add(); val captured = registry.cloudStreamList(repo, list)
        registry.cacheCloudStreamOffers(captured, offers(repo))
        val newer = offers(repo, 1)
        assertTrue(runCatching { registry.cacheCloudStreamOffers(captured, newer) }.isFailure)
        assertEquals(3, registry.cloudStreamOffers(url).size)
        val current = registry.cloudStreamList(repo, list)
        registry.removeCloudStreamRepository(repo)
        assertTrue(registry.cloudStreamOffers(url).isEmpty()); assertTrue(registry.cloudStreamRepositories().isEmpty())
        assertTrue(runCatching { registry.cacheCloudStreamOffers(current, newer) }.isFailure)
        val tombstone = registry.cloudStreamRepository(url)!!
        assertFalse(tombstone.active)
        assertTrue(runCatching { registry.addCloudStreamRepository(manifest(), repo.lifecycle) }.isFailure)
        val readded = registry.addCloudStreamRepository(manifest(), tombstone.lifecycle)
        assertTrue(readded.lifecycle > repo.lifecycle); assertTrue(registry.cloudStreamOffers(url).isEmpty())
    }

    @Test fun changingListMembershipRetiresOnlyItsCachedMetadata() = runBlocking<Unit> {
        val repo = add(); val captured = registry.cloudStreamList(repo, list)
        registry.cacheCloudStreamOffers(captured, offers(repo))
        val alternative = "https://catalogue.example/alternative.json"
        val changed = registry.refreshCloudStreamRepository(repo, manifest(listOf(alternative)))
        assertTrue(registry.cloudStreamOffers(url).isEmpty())
        assertTrue(runCatching { registry.cacheCloudStreamOffers(captured, offers(repo)) }.isFailure)
        registry.cacheCloudStreamOffers(registry.cloudStreamList(changed, alternative), offers(changed, 2, alternative))
        assertEquals(2, registry.cloudStreamOffers(url).size)
    }

    @Test fun byteReviewRequiresExactOfferAndListGenerationEvenWhenRefreshHasIdenticalRows() = runBlocking<Unit> {
        val repo = add(); val entries = offers(repo)
        registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), entries)
        val review = registry.reviewCloudStreamOffer(repo, entries.first().offerKey)
        registry.requireCurrentCloudStreamOffer(review)
        assertTrue(runCatching { registry.reviewCloudStreamOffer(repo, "a".repeat(64)) }.isFailure)
        registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), entries)
        assertTrue(runCatching { registry.requireCurrentCloudStreamOffer(review) }.isFailure)
        val fresh = registry.reviewCloudStreamOffer(repo, entries.first().offerKey)
        registry.requireCurrentCloudStreamOffer(fresh)
        registry.removeCloudStreamRepository(repo)
        assertTrue(runCatching { registry.requireCurrentCloudStreamOffer(fresh) }.isFailure)
    }

    @Test fun transactionFailureRollsBackReplacementAndItsVisibleRevision() = runBlocking<Unit> {
        val repo = add(); registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), offers(repo))
        val current = registry.cloudStreamList(repo, list); val before = registry.cloudStreamOffers(url).map { it.offerKey }
        database.registryTransaction {
            execSQL("CREATE TRIGGER reject_native_insert BEFORE INSERT ON extension_native_offers BEGIN SELECT RAISE(ABORT,'fixture'); END")
        }
        try {
            try { registry.cacheCloudStreamOffers(current, offers(repo, 1)); fail("Partial native catalogue committed") }
            catch (_: SQLiteException) { }
        } finally { database.registryTransaction { execSQL("DROP TRIGGER reject_native_insert") } }
        assertEquals(before, registry.cloudStreamOffers(url).map { it.offerKey })
        assertEquals(current.revision, registry.cloudStreamList(repo, list).revision)
    }

    @Test fun damagedPayloadsAndUnboundedPagesAreRejected() = runBlocking<Unit> {
        val repo = add(); registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), offers(repo))
        assertTrue(runCatching { registry.cloudStreamOffers(url, -1) }.isFailure)
        assertTrue(runCatching { registry.cloudStreamOffers(url, limit = 129) }.isFailure)
        database.registryTransaction { execSQL("UPDATE extension_native_offers SET display_name='changed'") }
        assertTrue(runCatching { registry.cloudStreamOffers(url) }.isFailure)
        val fresh = registry.cloudStreamList(repo, list)
        registry.cacheCloudStreamOffers(fresh, offers(repo))
        assertEquals(3, registry.cloudStreamOffers(url).size)
    }

    @Test fun signedAndNativeRepositoriesShareTheSameBoundedHistory() = runBlocking<Unit> {
        registry.add(ExtensionRepositoryTrust.Official)
        val bytes = """{"name":"Fixture","pluginLists":[]}""".toByteArray()
        for (index in 1..63) {
            registry.addCloudStreamRepository(CloudStreamRepositoryFormat.manifest("https://repository$index.example/repo.json", bytes), 0)
        }
        assertTrue(runCatching {
            registry.addCloudStreamRepository(CloudStreamRepositoryFormat.manifest("https://overflow.example/repo.json", bytes), 0)
        }.isFailure)
        assertTrue(runCatching {
            registry.add(ExtensionRepositoryTrust("other", "https://other.example/extensions/", emptyMap()))
        }.isFailure)
        assertEquals(63, registry.cloudStreamRepositories().size); assertEquals(1, registry.repositories().size)
    }

    @Test fun schemaTwelveUpgradeKeepsExactMediaAndOutboxAndAddsOnlyEmptyNativeMetadata() = runBlocking<Unit> {
        val row = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(42))); put("title", "Original")
        })
        database.transaction("viewer") { activateBinding(CloudBinding("account", "remote")); put(row) }
        val pending = database.transaction("viewer") { outbox() }
        val signed = registry.add(ExtensionRepositoryTrust.Official)
        val receipt = TrackerWorkReceipt(java.util.UUID.randomUUID().toString(), null, null, null, buildJsonObject { put("valid", true) })
        val retained = database.retainTrackerWork(receipt, TrackerWorkReason.UNKNOWN_ORIGIN)
        database.writableDatabase.apply {
            execSQL("DROP TABLE extension_native_offers"); execSQL("DROP TABLE extension_native_lists"); execSQL("DROP TABLE extension_native_repositories")
            version = 12
        }
        reopen()
        assertEquals(MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        database.transaction("viewer") { assertEquals(row, entity(row.collection, row.key)); assertEquals(pending, outbox()) }
        assertEquals(signed, registry.repositories().single()); assertEquals(retained, database.trackerWorkReceipt(receipt.workId))
        assertTrue(registry.cloudStreamRepositories().isEmpty()); assertTrue(registry.installedSources().isEmpty())
        val repo = add(); registry.cacheCloudStreamOffers(registry.cloudStreamList(repo, list), offers(repo))
        database.transaction("viewer") { assertEquals(row, entity(row.collection, row.key)); assertEquals(pending, outbox()) }
    }
}

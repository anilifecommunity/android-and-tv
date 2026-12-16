package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.storage.MediaDatabase
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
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
class NativeRepositoryInventoryTest {
    private lateinit var database: MediaDatabase
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var inventory: NativeRepositoryInventory
    private val repo = "https://repository.example/repo.json"
    private val list = "https://catalogue.example/plugins.json"
    private val requested = CopyOnWriteArrayList<String>()
    private val responses = ConcurrentHashMap<String, (Request) -> Response>()
    private val manifest = """{"name":"Fixture","pluginLists":["$list"]}"""
    private val plugins = """[{"internalName":"Fixture","name":"Fixture","url":"https://download.example/fixture.cs3","version":7}]"""

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("native-inventory.db")
        database = MediaDatabase(context, "native-inventory.db")
        registry = ExtensionRepositoryRegistry(database, clock = { 1_800_000_000L })
        val client = NativeRepositoryMetadataClient(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); requested += request.url.toString()
            requireNotNull(responses[request.url.toString()])(request)
        }.build())
        inventory = NativeRepositoryInventory(registry, client)
        responses[repo] = { response(it, manifest) }; responses[list] = { response(it, plugins) }
    }
    @After fun close() { database.close(); RuntimeEnvironment.getApplication().deleteDatabase("native-inventory.db") }
    private fun response(request: Request, body: String) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .message("fixture").code(200).body(body.toResponseBody()).build()

    @Test fun proposalDoesNotPersistOrDownloadPackagesAndOnlyExplicitAddStoresInventory() = runBlocking<Unit> {
        val before = database.changes.value
        val proposal = inventory.review(repo)
        assertEquals(listOf(repo), requested.toList()); assertEquals(before, database.changes.value)
        assertTrue(registry.cloudStreamRepositories().isEmpty()); assertTrue(registry.installedSources().isEmpty())
        val added = inventory.add(proposal)
        assertEquals(repo, added.manifest.url); assertTrue(registry.cloudStreamOffers(repo).isEmpty())
        inventory.refreshList(added, list)
        assertEquals(listOf(repo, list), requested.toList()); assertEquals(1, registry.cloudStreamOffers(repo).size)
        assertTrue(registry.installedSources().isEmpty())
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun removedAndReaddedRepositoryRejectsAnEarlierProposal() = runBlocking<Unit> {
        val initial = inventory.add(inventory.review(repo))
        val proposal = inventory.review(repo)
        registry.removeCloudStreamRepository(initial)
        val fresh = inventory.add(inventory.review(repo))
        assertTrue(fresh.lifecycle > initial.lifecycle)
        assertTrue(runCatching { inventory.add(proposal) }.isFailure)
    }

    @Test fun refreshFetchesOnlySelectedMetadataAndFailureRetainsCachedPackages() = runBlocking<Unit> {
        val initial = inventory.add(inventory.review(repo)); inventory.refreshList(initial, list)
        val before = registry.cloudStreamOffers(repo).single().offerKey
        responses[list] = { throw IOException("fixture") }
        assertTrue(runCatching { inventory.refreshList(initial, list) }.isFailure)
        assertTrue(registry.cloudStreamList(initial, list).refreshFailed)
        assertEquals(before, registry.cloudStreamOffers(repo).single().offerKey)
        val count = requested.size
        assertTrue(runCatching { inventory.refreshList(initial, "https://other.example/list.json") }.isFailure)
        assertEquals(count, requested.size)
        responses[repo] = { throw IOException("fixture") }
        assertTrue(runCatching { inventory.refresh(initial) }.isFailure)
        assertTrue(registry.cloudStreamRepository(repo)!!.refreshFailed)
        assertEquals(before, registry.cloudStreamOffers(repo).single().offerKey)
    }

    @Test fun metadataRefreshChangesMembershipWithoutFetchingAnyListOrCode() = runBlocking<Unit> {
        val initial = inventory.add(inventory.review(repo)); inventory.refreshList(initial, list)
        val alternative = "https://other.example/plugins.json"
        responses[repo] = { response(it, """{"name":"Changed","pluginLists":["$alternative"]}""") }
        val changed = inventory.refresh(initial)
        assertEquals(listOf(alternative), changed.manifest.pluginLists)
        assertEquals(listOf(repo, list, repo), requested.toList()); assertTrue(registry.cloudStreamOffers(repo).isEmpty())
    }

    @Test fun lateListResponseAndItsFailureCannotOverwriteNewRepositoryLifetime() = runBlocking<Unit> {
        val initial = inventory.add(inventory.review(repo)); inventory.refreshList(initial, list)
        responses[list] = { request ->
            runBlocking {
                registry.removeCloudStreamRepository(initial)
                inventory.add(inventory.review(repo))
            }
            response(request, plugins)
        }
        assertTrue(runCatching { inventory.refreshList(initial, list) }.isFailure)
        val current = registry.cloudStreamRepository(repo)!!
        assertTrue(current.lifecycle > initial.lifecycle); assertFalse(current.refreshFailed)
        assertFalse(registry.cloudStreamList(current, list).refreshFailed); assertTrue(registry.cloudStreamOffers(repo).isEmpty())
    }

    @Test fun cancelledCallerDoesNotRecordRefreshFailureOrNewMetadata() = runBlocking<Unit> {
        val initial = inventory.add(inventory.review(repo)); inventory.refreshList(initial, list)
        val before = registry.cloudStreamList(initial, list)
        val entered = CompletableDeferred<Unit>(); val release = java.util.concurrent.CountDownLatch(1)
        responses[list] = { request -> entered.complete(Unit); release.await(10, java.util.concurrent.TimeUnit.SECONDS); response(request, "[]") }
        val job = launch { inventory.refreshList(initial, list) }
        try {
            withTimeout(5000) { entered.await() }
            job.cancelAndJoin()
        } finally { release.countDown() }
        val after = registry.cloudStreamList(initial, list)
        assertEquals(before.revision, after.revision); assertFalse(after.refreshFailed)
        assertEquals(1, registry.cloudStreamOffers(repo).size)
    }
}

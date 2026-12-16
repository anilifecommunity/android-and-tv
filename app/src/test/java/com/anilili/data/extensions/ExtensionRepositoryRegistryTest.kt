package com.anilili.data.extensions

import android.app.Application
import android.database.sqlite.SQLiteException
import com.anilili.data.model.MediaKind
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.storage.CloudBinding
import com.anilili.data.storage.LocalCollection
import com.anilili.data.storage.LocalEntity
import com.anilili.data.storage.MediaDatabase
import com.anilili.data.storage.storageJson
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
class ExtensionRepositoryRegistryTest {
    private lateinit var database: MediaDatabase
    private lateinit var server: MockWebServer
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var trust: ExtensionRepositoryTrust
    private lateinit var vectors: JsonArray
    private val clock = AtomicLong()
    private val name = "registry.db"
    private val base get() = trust.baseUrl

    @Before fun open() {
        val context = RuntimeEnvironment.getApplication()
        val directory = context.getDatabasePath(name).parentFile!!
        check(directory.isDirectory || directory.mkdirs())
        database = MediaDatabase(context, name)
        server = MockWebServer().apply { start() }
        val fixture = javaClass.classLoader!!.getResourceAsStream("extension-contract/feed-policy-v1.json")!!
            .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject }
        vectors = fixture.getValue("vectors").jsonArray
        trust = ExtensionRepositoryTrust("anilife-official", fixture.getValue("baseUrl").jsonPrimitive.content,
            fixture.getValue("trustedKeys").jsonObject.mapValues { it.value.jsonPrimitive.content })
        clock.set(vectors.first().jsonObject.getValue("now").jsonPrimitive.long)
        connect()
    }

    private fun connect() {
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).build())
                .newBuilder().request(original).build()
        }.build()
        registry = ExtensionRepositoryRegistry(database, ExtensionFeedClient(transport), clock::get)
    }

    @After fun close() {
        server.shutdown()
        database.close()
        RuntimeEnvironment.getApplication().deleteDatabase(name)
    }

    private fun response(index: Int = 0): MockResponse = MockResponse().setBody(vectors[index].jsonObject.getValue("envelope").toString())
    private suspend fun initial(): CachedExtensionRepository {
        registry.add(trust)
        server.enqueue(response())
        return registry.refresh(base)
    }
    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("Expected registry rejection") } catch (expected: Exception) {
            if (expected is ExtensionSignatureUnavailable) throw expected
        }
    }

    @Test fun urlIdentityPreservesPathsAndAuthorities() {
        assertEquals(base, normalizeExtensionRepositoryUrl(base + "manifest.json"))
        assertEquals(base, normalizeExtensionRepositoryUrl(base.removeSuffix("/")))
        assertEquals("https://example.org/A/extensions/", normalizeExtensionRepositoryUrl(" HTTPS://EXAMPLE.ORG:443/A/extensions/manifest.json "))
        assertNotEquals(normalizeExtensionRepositoryUrl("https://example.org/A/extensions/"), normalizeExtensionRepositoryUrl("https://example.org/a/extensions/"))
        for (url in listOf("http://example.org/extensions/", "https://user@example.org/extensions/", base + "?key=value",
            base + "#fragment", "https://example.org:444/extensions/", "https://localhost/extensions/", "https://example.org/other/")) {
            try { normalizeExtensionRepositoryUrl(url); fail("Unsafe URL accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun namesAndExactCacheSurviveReopen() = runBlocking<Unit> {
        val first = initial()
        registry.rename(base, "  My sources  ")
        rejected { registry.rename(base, "\uD800") }
        server.enqueue(response(1))
        registry.refresh(base)
        assertEquals("My sources", registry.repositories().single().displayName)
        assertEquals(1, registry.repositories().size)
        database.close()
        database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        connect()
        val requests = server.requestCount
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
        assertEquals("My sources", registry.cached(base)!!.repository.displayName)
        assertEquals(requests, server.requestCount)
        registry.rename(base, " ")
        assertEquals(first.feed.name, registry.repositories().single().displayName)
    }

    @Test fun publishedOfficialFeedAuthenticatesAndPersists() = runBlocking<Unit> {
        val raw = javaClass.classLoader!!.getResourceAsStream("extension-contract/official-feed-sequence-2.json")!!.use { it.readBytes() }
        assertEquals("4b0d03ecc4e5b84956defe7c69cb3333b66362d14d0eb87edb99d3c3a08762ba", extensionSha256(raw))
        trust = ExtensionRepositoryTrust.Official
        val authenticated = ExtensionFeedVerifier.authenticate(raw, trust)
        clock.set(authenticated.payload.getValue("issuedAt").jsonPrimitive.long + 1)
        registry.add(trust)
        server.enqueue(MockResponse().setBody(raw.toString(Charsets.UTF_8)))
        val accepted = registry.refresh(base)
        assertEquals(2L, accepted.feed.state.sequence)
        assertEquals("9fe78e6153390d73aed8c68619bb307a5d4f6e14d7b76164f3b3c437add08161", accepted.feed.state.payloadSha256)
        assertEquals(setOf(MediaKind.NOVEL, MediaKind.MANGA), accepted.feed.packages.flatMap { it.contentKinds }.toSet())
        assertEquals(setOf("gutenberg", "mangapill"), accepted.feed.packages.map { it.sourceId }.toSet())
        assertTrue(accepted.feed.packages.all { it.compatibility(6, 22, "armeabi-v7a") == ExtensionCompatibility.APP_VERSION })
        assertTrue(accepted.feed.packages.all { it.compatibility(7, 22, "armeabi-v7a") == null })
        assertEquals(accepted.feed.state, registry.cached(base)!!.feed.state)
    }

    @Test fun removeReaddRetainsHistoryAndUserMedia() = runBlocking<Unit> {
        val first = initial()
        val item = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(42))); put("title", "Saved title")
        })
        database.transaction("profile-one") { activateBinding(CloudBinding("account-one", "remote-one")); put(item) }
        registry.remove(base)
        assertTrue(registry.repositories().isEmpty())
        assertNull(registry.cached(base))
        registry.add(trust)
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
        server.enqueue(response(4))
        rejected { registry.refresh(base) }
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
        database.transaction("profile-one") {
            assertEquals(item, entity(LocalCollection.LIBRARY, item.key)); assertEquals(1, outbox().size)
        }
    }

    @Test fun revokedCacheCanRefreshThroughApprovedRotation() = runBlocking<Unit> {
        initial()
        val oldKey = vectors[0].jsonObject.getValue("envelope").jsonObject.getValue("keyId").jsonPrimitive.content
        val next = trust.copy(revokedKeyIds = setOf(oldKey))
        registry.updateTrust(trust, next)
        rejected { registry.cached(base) }
        server.enqueue(response(2))
        assertEquals(2L, registry.refresh(base).feed.state.sequence)
        rejected { registry.updateTrust(trust, next) }
        rejected { registry.updateTrust(next, trust) }
        registry.remove(base)
        rejected { registry.add(trust) }
        registry.add(next)
        assertEquals(2L, registry.cached(base)!!.feed.state.sequence)
    }

    @Test fun expiredInventoryIsVisibleButNotFresh() = runBlocking<Unit> {
        val first = initial()
        clock.set(first.feed.expiresAt)
        val before = server.requestCount
        assertTrue(registry.cached(base)!!.stale)
        assertEquals(before, server.requestCount)
        server.enqueue(response())
        rejected { registry.refresh(base) }
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
    }

    @Test fun pinnedKeyIdsCannotBeErasedOrReassigned() = runBlocking<Unit> {
        val first = initial()
        val id = trust.publicKeys.keys.first()
        rejected { registry.updateTrust(trust, trust.copy(publicKeys = trust.publicKeys - id)) }
        rejected { registry.updateTrust(trust, trust.copy(publicKeys = trust.publicKeys + (id to "0".repeat(64)))) }
        val next = trust.copy(publicKeys = trust.publicKeys + ("reviewed-future" to ExtensionRepositoryTrust.Official.publicKeys.values.single()))
        registry.updateTrust(trust, next)
        assertEquals(next, registry.repositories().single().trust)
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
        assertTrue(database.transaction("profile-one") { outbox().isEmpty() })
    }

    @Test fun fullEnvelopeUsesBoundedCursorRows() = runBlocking<Unit> {
        registry.add(trust)
        val raw = vectors[0].jsonObject.getValue("envelope").toString().padEnd(MAX_EXTENSION_ENVELOPE_BYTES, ' ')
        server.enqueue(MockResponse().setBody(raw))
        val accepted = registry.refresh(base)
        database.registryTransaction {
            rawQuery("SELECT MAX(length(bytes)), COUNT(*) FROM extension_cache WHERE kind='envelope'", null).use {
                assertTrue(it.moveToFirst()); assertEquals(65536, it.getInt(0)); assertEquals(32, it.getInt(1))
            }
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name); connect()
        assertEquals(accepted.feed.state, registry.cached(base)!!.feed.state)
        assertEquals(extensionSha256(raw.toByteArray()), registry.repositories().single().envelopeSha256)
    }

    @Test fun failedCommitPreservesWholePreviousGeneration() = runBlocking<Unit> {
        val first = initial()
        database.registryTransaction {
            execSQL("CREATE TEMP TRIGGER fail_state BEFORE INSERT ON extension_cache WHEN NEW.kind='state' BEGIN SELECT RAISE(ABORT,'test disk failure'); END")
        }
        val before = database.changes.value
        clock.incrementAndGet()
        server.enqueue(response(1))
        try { registry.refresh(base); fail("Partial generation committed") } catch (_: SQLiteException) { }
        assertEquals(before, database.changes.value)
        assertEquals(first.repository, registry.repositories().single())
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
    }

    @Test fun damagedCacheNeverResetsAuthority() = runBlocking<Unit> {
        val first = initial()
        database.registryTransaction { execSQL("UPDATE extension_cache SET bytes=CAST('broken' AS BLOB) WHERE kind='envelope' AND part=0") }
        rejected { registry.cached(base) }
        server.enqueue(response())
        assertEquals(first.feed.state, registry.refresh(base).feed.state)
        database.registryTransaction { execSQL("UPDATE extension_cache SET bytes=CAST('broken' AS BLOB) WHERE kind='state' AND part=0") }
        val requests = server.requestCount
        rejected { registry.cached(base) }
        rejected { registry.refresh(base) }
        rejected { registry.add(trust) }
        assertEquals(requests, server.requestCount)
        assertEquals(1, registry.repositories().size)
        database.registryTransaction {
            rawQuery("SELECT bytes FROM extension_cache WHERE kind='state' AND part=0", null).use {
                assertTrue(it.moveToFirst()); assertArrayEquals("broken".toByteArray(), it.getBlob(0))
            }
        }
    }

    @Test fun racingRefreshCannotOverwriteNewerFeedOrRename() = runBlocking<Unit> {
        initial()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (count.incrementAndGet() == 1) { started.countDown(); check(release.await(10, TimeUnit.SECONDS)); return response() }
                return response(2)
            }
        }
        val older = async(Dispatchers.IO) { runCatching { registry.refresh(base) } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            registry.rename(base, "Kept during refresh")
            assertEquals(2L, registry.refresh(base).feed.state.sequence)
        } finally { release.countDown() }
        assertTrue(withTimeout(5000) { older.await() }.isFailure)
        assertEquals(2L, registry.cached(base)!!.feed.state.sequence)
        assertEquals("Kept during refresh", registry.repositories().single().displayName)
    }

    @Test fun removedLifecycleRejectsInFlightRefresh() = runBlocking<Unit> {
        val first = initial()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                started.countDown(); check(release.await(10, TimeUnit.SECONDS)); return response(2)
            }
        }
        val pending = async(Dispatchers.IO) { runCatching { registry.refresh(base) } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS)); registry.remove(base); registry.add(trust)
        } finally { release.countDown() }
        assertTrue(withTimeout(5000) { pending.await() }.isFailure)
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
    }

    @Test fun cancelledTransferKeepsCommittedInventory() = runBlocking<Unit> {
        val first = initial()
        server.enqueue(MockResponse().setBody("x".repeat(8192)).throttleBody(1, 1, TimeUnit.SECONDS))
        server.takeRequest(5, TimeUnit.SECONDS)
        val pending = async(Dispatchers.IO) { registry.refresh(base) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        withTimeout(3000) { pending.cancelAndJoin() }
        assertEquals(first.repository, registry.repositories().single())
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
    }

    @Test fun schemaOneUpgradeKeepsLibraryAndOutbox() = runBlocking<Unit> {
        val item = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(42))); put("title", "Saved title")
        })
        database.transaction("profile-one") { activateBinding(CloudBinding("account-one", "remote-one")); put(item) }
        dropInstallationTables()
        database.writableDatabase.apply {
            execSQL("DROP TABLE tracker_work_review")
            execSQL("DROP TABLE extension_cache"); execSQL("DROP TABLE extension_repositories"); version = 1
        }
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name); connect()
        assertTrue(registry.repositories().isEmpty())
        database.transaction("profile-one") {
            assertEquals(item, entity(LocalCollection.LIBRARY, item.key)); assertEquals(1, outbox().size)
            assertTrue(readingDownloads(1).isEmpty())
        }
        assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertTrue(registry.installedSources().isEmpty())
    }

    @Test fun schemaTwoUpgradeKeepsApprovedInventoryAndHighWater() = runBlocking<Unit> {
        val first = initial()
        registry.rename(base, "My sources")
        dropInstallationTables()
        database.writableDatabase.execSQL("DROP TABLE tracker_work_review")
        database.writableDatabase.version = 2
        database.close(); database = MediaDatabase(RuntimeEnvironment.getApplication(), name); connect()
        assertEquals(com.anilili.data.storage.MEDIA_DATABASE_VERSION, database.readableDatabase.version)
        assertEquals(first.feed.state, registry.cached(base)!!.feed.state)
        assertEquals("My sources", registry.repositories().single().displayName)
        assertTrue(registry.installedSources().isEmpty())
        database.transaction("profile-one") { assertTrue(readingDownloads(1).isEmpty()) }
    }

    private fun dropInstallationTables() {
        database.writableDatabase.apply {
            execSQL("DROP TABLE anime_local")
            execSQL("DROP TABLE source_bindings")
            execSQL("DROP TABLE reading_downloads")
            execSQL("DROP TABLE reading_positions")
            execSQL("DROP TABLE extension_package_snapshots")
            execSQL("DROP TABLE extension_artifact_chunks")
            execSQL("DROP TABLE extension_artifacts")
            execSQL("DROP TABLE extension_installations")
            execSQL("DROP TABLE extension_source_aliases")
        }
    }
}

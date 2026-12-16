package com.anilili.data.extensions

import android.app.Application
import android.database.sqlite.SQLiteException
import com.anilili.data.storage.MediaDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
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
class ExtensionPackageStagingTest {
    private val trust = ExtensionRepositoryTrust.Official
    private val clock = AtomicLong()
    private lateinit var database: MediaDatabase
    private lateinit var server: MockWebServer
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var source: ExtensionPackage
    private lateinit var feed: AcceptedExtensionFeed
    private lateinit var envelope: ByteArray
    private lateinit var artifacts: Map<String, ByteArray>
    private val name = "source-staging.db"

    private fun raw(name: String) = javaClass.classLoader!!
        .getResourceAsStream("extension-contract/$name")!!.use { it.readBytes() }

    @Before fun open() = runBlocking<Unit> {
        envelope = raw("official-feed-sequence-3.json")
        clock.set(ExtensionFeedVerifier.authenticate(envelope, trust).payload.getValue("issuedAt").jsonPrimitive.long + 1)
        feed = ExtensionFeedVerifier.accept(envelope, trust, clock.get())
        source = feed.packages.single { it.sourceId == "gutenberg" }
        artifacts = mapOf(
            source.code.url.substringAfter("https://anilifecommunity.github.io") to raw("official-gutenberg.js"),
            source.licence.url.substringAfter("https://anilifecommunity.github.io") to raw("official-sources-LICENSE.txt"),
            source.provenance.url.substringAfter("https://anilifecommunity.github.io") to raw("official-gutenberg-provenance.json"),
        )
        val context = RuntimeEnvironment.getApplication()
        val directory = context.getDatabasePath(name).parentFile!!
        check(directory.isDirectory || directory.mkdirs())
        database = MediaDatabase(context, name)
        server = MockWebServer().apply { start() }
        respond { request -> artifacts[request.path]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404) }
        connect()
        registry.add(trust)
        registry.refresh(trust.baseUrl)
    }

    private fun connect() {
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            check(original.url.host == "anilifecommunity.github.io")
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).build())
                .newBuilder().request(original).build()
        }.build()
        registry = ExtensionRepositoryRegistry(database, ExtensionFeedClient(transport), clock::get)
    }

    private fun respond(artifact: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/media-index/extensions/manifest.json") MockResponse().setBody(Buffer().write(envelope))
                else artifact(request)
        }
    }

    @After fun close() {
        server.shutdown()
        database.close()
        RuntimeEnvironment.getApplication().deleteDatabase(name)
    }

    private suspend fun stage(expected: String = source.entrySha256, app: Long = 7) =
        registry.stagePackage(trust.baseUrl, source.identity, expected, app, 22, "armeabi-v7a")

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("Expected staging refusal") } catch (_: IllegalArgumentException) { }
    }

    @Test fun exactPublishedArtifactsAreStagedWithoutChangingTheRegistryAndCannotBeMutated() = runBlocking<Unit> {
        val changes = registry.changes.value
        val staged = stage()
        assertEquals(4, server.requestCount)
        assertEquals(changes, registry.changes.value)
        assertEquals("1.0.4", staged.source.version)
        assertEquals(3L, staged.sequence)
        assertArrayEquals(raw("official-gutenberg.js"), staged.codeBytes())
        assertArrayEquals(raw("official-sources-LICENSE.txt"), staged.licenceBytes())
        assertArrayEquals(raw("official-gutenberg-provenance.json"), staged.provenanceBytes())
        staged.codeBytes().fill(0)
        staged.envelopeBytes().fill(0)
        assertArrayEquals(raw("official-gutenberg.js"), staged.codeBytes())
        assertArrayEquals(envelope, staged.envelopeBytes())
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
    }

    @Test fun staleOffersAndIncompatibleAppsFailBeforeAnyArtifactRequests() = runBlocking<Unit> {
        rejected { stage(expected = "0".repeat(64)) }
        rejected { stage(app = 6) }
        clock.set(feed.expiresAt)
        rejected { stage() }
        assertEquals(1, server.requestCount)
    }

    @Test fun sourceIntegrityFailureCancelsOtherStagingReadsAndPreservesInventory() = runBlocking<Unit> {
        respond { request ->
            if (request.path!!.endsWith(source.code.sha256 + ".js")) {
                val tampered = raw("official-gutenberg.js").apply { this[0] = (this[0].toInt() xor 1).toByte() }
                MockResponse().setBody(Buffer().write(tampered))
            } else MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }
        withTimeout(3000) { rejected { stage() } }
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
    }

    @Test fun callerCancellationStopsStagingWithoutWritingAnyInstallationState() = runBlocking<Unit> {
        val started = CountDownLatch(1)
        respond { started.countDown(); MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val changes = registry.changes.value
        val task = async(Dispatchers.Default) { stage() }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        withTimeout(3000) { task.cancelAndJoin() }
        assertEquals(changes, registry.changes.value)
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
    }

    @Test fun inventoryThatExpiresDuringNetworkStagingCannotBeHandedToTheInstaller() = runBlocking<Unit> {
        respond { request ->
            clock.set(feed.expiresAt)
            artifacts[request.path]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
        }
        rejected { stage() }
        assertTrue(registry.cached(trust.baseUrl)!!.stale)
    }

    @Test fun atomicInstallationSurvivesReopenExpiryAndRepositoryRemovalWithoutNetwork() = runBlocking<Unit> {
        val installed = registry.commitPackage(stage(), 7, 22, "armeabi-v7a")
        assertTrue(installed.active)
        assertEquals(1L, installed.lifecycle)
        assertNull(installed.previousEntrySha256)
        assertEquals(listOf(installed), registry.installedSources())
        database.close()
        database = MediaDatabase(RuntimeEnvironment.getApplication(), name)
        connect()
        clock.set(feed.expiresAt + 1)
        registry.remove(trust.baseUrl)
        val requests = server.requestCount
        val loaded = registry.loadInstalledPackage(installed.ownerKey, 7, 22, "armeabi-v7a")
        assertEquals(installed, loaded.installation)
        assertEquals(source, loaded.artifacts.source)
        assertArrayEquals(raw("official-gutenberg.js"), loaded.artifacts.codeBytes())
        assertEquals(requests, server.requestCount)
        assertEquals(installed, registry.installationFor(trust.baseUrl, source.identity))
    }

    @Test fun uninstallInvalidatesAnAlreadyStagedUpdateAndCollectsOnlyPackageStorage() = runBlocking<Unit> {
        val installed = registry.commitPackage(stage(), 7, 22, "armeabi-v7a")
        val pending = stage()
        registry.uninstallSource(installed.ownerKey, installed.lifecycle)
        try { registry.commitPackage(pending, 7, 22, "armeabi-v7a"); fail("Stale update reinstalled the source") }
        catch (_: IllegalStateException) { }
        assertTrue(registry.installedSources().isEmpty())
        val tombstone = registry.installationFor(trust.baseUrl, source.identity)!!
        assertFalse(tombstone.active)
        assertEquals(installed.lifecycle + 1, tombstone.lifecycle)
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM extension_artifacts", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            rawQuery("SELECT COUNT(*) FROM extension_package_snapshots", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
    }

    @Test fun failedFinalPointerWriteRollsBackEveryArtifactAndKeepsHistory() = runBlocking<Unit> {
        val staged = stage()
        val changes = registry.changes.value
        database.registryTransaction {
            execSQL("CREATE TEMP TRIGGER install_failure BEFORE UPDATE ON extension_installations WHEN NEW.active=1 BEGIN SELECT RAISE(ABORT,'test disk failure'); END")
        }
        try { registry.commitPackage(staged, 7, 22, "armeabi-v7a"); fail("Failed pointer write was accepted") }
        catch (_: SQLiteException) { }
        assertEquals(changes, registry.changes.value)
        assertNull(registry.installationFor(trust.baseUrl, source.identity))
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM extension_artifacts", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
    }

    @Test fun loadingRejectsCorruptBytesAndExplicitVerifiedInstallationRepairsOnlyThoseBytes() = runBlocking<Unit> {
        val installed = registry.commitPackage(stage(), 7, 22, "armeabi-v7a")
        database.registryTransaction {
            execSQL("UPDATE extension_artifact_chunks SET bytes=? WHERE sha256=? AND part=0", arrayOf("bad".toByteArray(), source.code.sha256))
        }
        rejected { registry.loadInstalledPackage(installed.ownerKey, 7, 22, "armeabi-v7a") }
        val repaired = registry.commitPackage(stage(), 7, 22, "armeabi-v7a")
        assertEquals(installed.ownerKey, repaired.ownerKey)
        assertEquals(installed.lifecycle + 1, repaired.lifecycle)
        assertNull(repaired.previousEntrySha256)
        assertArrayEquals(raw("official-gutenberg.js"), registry.loadInstalledPackage(installed.ownerKey, 7, 22, "armeabi-v7a").artifacts.codeBytes())
        assertEquals(feed.state, registry.cached(trust.baseUrl)!!.feed.state)
    }

    @Test fun changedPublisherApprovalInvalidatesStagingAndDisablesOldSignedCode() = runBlocking<Unit> {
        val installed = registry.commitPackage(stage(), 7, 22, "armeabi-v7a")
        val pending = stage()
        registry.updateTrust(trust, trust.copy(revokedKeyIds = trust.publicKeys.keys))
        try { registry.commitPackage(pending, 7, 22, "armeabi-v7a"); fail("Stale publisher approval was accepted") }
        catch (failure: IllegalStateException) { if (failure is ExtensionSignatureUnavailable) throw failure }
        rejected { registry.loadInstalledPackage(installed.ownerKey, 7, 22, "armeabi-v7a") }
        assertEquals(listOf(installed), registry.installedSources())
    }
}

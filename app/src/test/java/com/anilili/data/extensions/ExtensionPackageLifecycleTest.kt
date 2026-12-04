package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.model.legacyAndroidAnimeRef
import com.anilili.data.storage.*
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
class ExtensionPackageLifecycleTest {
    private val publishers = ConcurrentHashMap<String, FixtureExtensionPublisher>()
    private val envelopes = ConcurrentHashMap<String, ByteArray>()
    private val clock = AtomicLong()
    private lateinit var database: MediaDatabase
    private lateinit var server: MockWebServer
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var publisher: FixtureExtensionPublisher
    private val name = "source-lifecycle.db"

    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val directory = context.getDatabasePath(name).parentFile!!
        check(directory.isDirectory || directory.mkdirs())
        database = MediaDatabase(context, name)
        publisher = FixtureExtensionPublisher()
        clock.set(publisher.now + 100)
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val host = request.getHeader("X-Fixture-Origin")!!
                    val bytes = if (request.path!!.endsWith("/manifest.json")) envelopes[host] else publishers[host]?.artifacts?.get(request.path)
                    return bytes?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            check(publishers.containsKey(original.url.host))
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).header("X-Fixture-Origin", original.url.host).build())
                .newBuilder().request(original).build()
        }.build()
        registry = ExtensionRepositoryRegistry(database, ExtensionFeedClient(transport), clock::get)
        add(publisher)
    }

    @After fun close() {
        server.shutdown(); database.close()
        RuntimeEnvironment.getApplication().deleteDatabase(name)
    }

    private suspend fun add(value: FixtureExtensionPublisher, paddingBytes: Int = 0) {
        val host = URI(value.base).host
        publishers[host] = value
        envelopes[host] = value.publish(1, paddingBytes)
        registry.add(value.trust); registry.refresh(value.base)
    }

    private suspend fun update(version: Int, revoked: List<String> = emptyList()) {
        envelopes[URI(publisher.base).host] = publisher.publish(version, revoked = revoked)
        registry.refresh(publisher.base)
    }

    private suspend fun prepare(value: FixtureExtensionPublisher = publisher): StagedExtensionPackage {
        val source = registry.cached(value.base)!!.feed.packages.single()
        return registry.stagePackage(value.base, source.identity, source.entrySha256, 7, 22, "armeabi-v7a")
    }

    private suspend fun install(value: FixtureExtensionPublisher = publisher) = registry.commitPackage(prepare(value), 7, 22, "armeabi-v7a")

    private suspend fun refused(block: suspend () -> Unit) {
        try { block(); fail("Expected lifecycle refusal") }
        catch (failure: IllegalArgumentException) { }
        catch (failure: IllegalStateException) { if (failure is ExtensionSignatureUnavailable) throw failure }
    }

    @Test fun signedUpdatesAndExplicitRollbackPreserveAcceptedHighWaterAndKnownGoodVersion() = runBlocking<Unit> {
        val first = install()
        update(2)
        val second = install()
        val accepted = registry.cached(publisher.base)!!.feed.state
        assertEquals(first.entrySha256, second.previousEntrySha256)
        assertEquals(2L, registry.loadInstalledPackage(second.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.versionCode)
        val rollback = registry.rollbackSource(second.ownerKey, second.lifecycle, 7, 22, "armeabi-v7a")
        assertEquals(1L, rollback.versionCode)
        assertEquals(second.entrySha256, rollback.previousEntrySha256)
        assertEquals(accepted, registry.cached(publisher.base)!!.feed.state)
        assertEquals(1L, registry.loadInstalledPackage(rollback.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.versionCode)
        update(3)
        val third = install()
        assertEquals(first.entrySha256, third.previousEntrySha256)
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM extension_package_snapshots", null).use { it.moveToFirst(); assertEquals(2, it.getInt(0)) }
        }
    }

    @Test fun aNewRevocationPreventsRollbackWithoutReplacingTheCurrentSource() = runBlocking<Unit> {
        val first = install()
        val oldHash = registry.loadInstalledPackage(first.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.code.sha256
        update(2)
        val second = install()
        update(2, revoked = listOf(oldHash))
        refused { registry.rollbackSource(second.ownerKey, second.lifecycle, 7, 22, "armeabi-v7a") }
        assertEquals(second, registry.installationFor(publisher.base, publisher.identity))
        assertEquals(2L, registry.loadInstalledPackage(second.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.versionCode)
    }

    @Test fun largeCodeUsesSmallCursorRowsAndRestoresTheExactBytes() = runBlocking<Unit> {
        val large = FixtureExtensionPublisher("https://large-fixture.example/extensions/")
        add(large, paddingBytes = 200_000)
        val installed = install(large)
        val loaded = registry.loadInstalledPackage(installed.ownerKey, 7, 22, "armeabi-v7a")
        assertTrue(loaded.artifacts.codeBytes().size > 200_000)
        database.registryTransaction {
            rawQuery("SELECT MAX(length(bytes)),COUNT(*) FROM extension_artifact_chunks WHERE sha256=?", arrayOf(loaded.artifacts.source.code.sha256)).use {
                it.moveToFirst(); assertTrue(it.getInt(0) <= 65536); assertTrue(it.getInt(1) >= 4)
            }
        }
    }

    @Test fun identicalMirrorsRemainSeparateUntilReviewedAndKeepOneExplicitInstallationOrigin() = runBlocking<Unit> {
        val mirror = FixtureExtensionPublisher("https://mirror-fixture.example/extensions/")
        add(mirror)
        val first = install()
        val requests = server.requestCount
        val second = install(mirror)
        assertEquals("Verified shared bytes should not be downloaded again", requests, server.requestCount)
        assertNotEquals(first.ownerKey, second.ownerKey)
        assertEquals(2, registry.installedSources().size)
        database.registryTransaction {
            rawQuery("SELECT COUNT(*) FROM extension_artifacts", null).use { it.moveToFirst(); assertEquals(5, it.getInt(0)) }
        }
        val primary = registry.reviewSource(publisher.base, publisher.identity)
        val alternate = registry.reviewSource(mirror.base, mirror.identity)
        val staleUpdate = prepare(mirror)
        refused { registry.approveSourceAlias(primary, alternate, 7, 22, "armeabi-v7a") }
        registry.approveSourceAlias(primary, alternate, 7, 22, "armeabi-v7a", second.lifecycle)
        assertEquals(listOf(first), registry.installedSources())
        assertEquals(first, registry.installationFor(mirror.base, mirror.identity))
        refused { registry.commitPackage(staleUpdate, 7, 22, "armeabi-v7a") }
        refused { registry.commitPackage(prepare(mirror), 7, 22, "armeabi-v7a") }
        registry.remove(mirror.base)
        assertEquals(first, registry.loadInstalledPackage(first.ownerKey, 7, 22, "armeabi-v7a").installation)
        assertEquals(first, registry.installationFor(mirror.base, mirror.identity))
    }

    @Test fun sameNameDifferentBytesAndLanguageVariantsCannotCreateAnAlias() = runBlocking<Unit> {
        val fork = FixtureExtensionPublisher("https://fork-fixture.example/extensions/", scalar = 4)
        add(fork, paddingBytes = 1)
        val french = FixtureExtensionPublisher("https://french-fixture.example/extensions/", languages = listOf("fr"))
        add(french)
        val primary = registry.reviewSource(publisher.base, publisher.identity)
        val forkReview = registry.reviewSource(fork.base, fork.identity)
        val frenchReview = registry.reviewSource(french.base, french.identity)
        assertNotEquals(primary.ownerKey, forkReview.ownerKey)
        assertNotEquals(primary.ownerKey, frenchReview.ownerKey)
        refused { registry.approveSourceAlias(primary, forkReview, 7, 22, "armeabi-v7a") }
        refused { registry.approveSourceAlias(primary, frenchReview, 7, 22, "armeabi-v7a") }
        assertEquals(forkReview.ownerKey, registry.reviewSource(fork.base, fork.identity).ownerKey)
    }

    @Test fun changedOffersAndRepositoryLifecyclesInvalidateAnOpenAliasReview() = runBlocking<Unit> {
        val mirror = FixtureExtensionPublisher("https://mirror-fixture.example/extensions/")
        add(mirror)
        val primary = registry.reviewSource(publisher.base, publisher.identity)
        val alternate = registry.reviewSource(mirror.base, mirror.identity)
        envelopes[URI(mirror.base).host] = mirror.publish(2)
        registry.refresh(mirror.base)
        refused { registry.approveSourceAlias(primary, alternate, 7, 22, "armeabi-v7a") }
        val refreshed = registry.reviewSource(mirror.base, mirror.identity)
        registry.remove(mirror.base); registry.add(mirror.trust)
        refused { registry.approveSourceAlias(primary, refreshed, 7, 22, "armeabi-v7a") }
    }

    @Test fun sourceRemovalNeverDeletesUserMediaOrItsCloudOutbox() = runBlocking<Unit> {
        val item = LocalEntity(LocalCollection.LIBRARY, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(42))); put("title", "Saved title")
        })
        database.transaction("profile-one") { activateBinding(CloudBinding("account-one", "remote-one")); put(item) }
        val installed = install()
        registry.remove(publisher.base)
        registry.uninstallSource(installed.ownerKey, installed.lifecycle)
        database.transaction("profile-one") {
            assertEquals(item, entity(LocalCollection.LIBRARY, item.key)); assertEquals(1, outbox().size)
        }
    }

    @Test fun aliasApprovalCannotDiscardTheOnlyWorkingCopyForARevokedInstalledVersion() = runBlocking<Unit> {
        val mirror = FixtureExtensionPublisher("https://mirror-fixture.example/extensions/")
        add(mirror)
        val first = install()
        val second = install(mirror)
        val oldHash = registry.loadInstalledPackage(first.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.code.sha256
        update(2, revoked = listOf(oldHash))
        refused { registry.approveSourceAlias(registry.reviewSource(publisher.base, publisher.identity),
            registry.reviewSource(mirror.base, mirror.identity), 7, 22, "armeabi-v7a", second.lifecycle) }
        assertEquals(2, registry.installedSources().size)
        assertEquals(second, registry.loadInstalledPackage(second.ownerKey, 7, 22, "armeabi-v7a").installation)
    }

    @Test fun corruptOrCyclicLocalAliasApprovalsCannotChangeSourceOwnership() = runBlocking<Unit> {
        val mirror = FixtureExtensionPublisher("https://mirror-fixture.example/extensions/")
        add(mirror)
        val primary = registry.reviewSource(publisher.base, publisher.identity)
        val alternate = registry.reviewSource(mirror.base, mirror.identity)
        registry.approveSourceAlias(primary, alternate, 7, 22, "armeabi-v7a")
        database.registryTransaction {
            execSQL("UPDATE extension_source_aliases SET review_sha256=?", arrayOf("0".repeat(64)))
        }
        refused { registry.installationFor(mirror.base, mirror.identity) }
        database.registryTransaction {
            delete("extension_source_aliases", null, null)
            for ((from, to) in listOf(primary.ownerKey to alternate.ownerKey, alternate.ownerKey to primary.ownerKey)) {
                val raw = extensionCanonical(buildJsonObject {
                    put("format", "anilife.source-alias.v1"); put("from", from); put("to", to)
                })
                execSQL("INSERT INTO extension_source_aliases(offer_key,owner_key,review_sha256,review_json) VALUES(?,?,?,?)",
                    arrayOf(from, to, extensionSha256(raw), raw.toString(Charsets.UTF_8)))
            }
        }
        refused { registry.installationFor(mirror.base, mirror.identity) }
        assertTrue(registry.installedSources().isEmpty())
    }
}

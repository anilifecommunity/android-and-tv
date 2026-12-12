package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.storage.MediaDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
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
class SourcePackageInstallerTest {
    private lateinit var database: MediaDatabase
    private lateinit var server: MockWebServer
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var installer: SourcePackageInstaller
    private lateinit var source: ExtensionPackage
    private val publisher = FixtureExtensionPublisher()
    private lateinit var envelope: ByteArray
    private val gate = CountDownLatch(1)
    private val requested = CountDownLatch(1)

    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        check(context.getDatabasePath("source-installer.db").parentFile!!.let { it.isDirectory || it.mkdirs() })
        database = MediaDatabase(context, "source-installer.db")
        envelope = publisher.publish(1)
        server = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path!!.endsWith("manifest.json")) return MockResponse().setBody(Buffer().write(envelope))
                    requested.countDown()
                    check(gate.await(10, TimeUnit.SECONDS))
                    return publisher.artifacts[request.path]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val original = chain.request()
            check(original.url.host == java.net.URI(publisher.base).host)
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath)).build()).newBuilder().request(original).build()
        }.build()
        registry = ExtensionRepositoryRegistry(database, ExtensionFeedClient(client)) { publisher.now + 100 }
        registry.add(publisher.trust); registry.refresh(publisher.base)
        source = registry.cached(publisher.base)!!.feed.packages.single()
        installer = SourcePackageInstaller(registry, true, 7, 22, "armeabi-v7a")
    }

    @After fun close() {
        gate.countDown(); server.shutdown(); database.close()
        RuntimeEnvironment.getApplication().deleteDatabase("source-installer.db")
    }

    private suspend fun install() = installer.install(publisher.base, source.identity, source.entrySha256)

    @Test fun manualInstallationPreemptsAndJoinsTheSameBackgroundOwner() = runBlocking<Unit> {
        val background = async { installer.install(publisher.base, source.identity, source.entrySha256, background = true) }
        withTimeout(5000) { installer.active.first { it.isNotEmpty() } }
        assertFalse(installer.foregroundBusy.value)
        assertTrue(withContext(Dispatchers.IO) { requested.await(5, TimeUnit.SECONDS) })
        val manual = async { install() }
        withTimeout(5000) { installer.foregroundBusy.first { it } }
        withTimeout(5000) { background.join() }
        assertTrue(background.isCancelled)
        gate.countDown()
        assertTrue(withTimeout(5000) { manual.await() }.active)
        assertFalse(installer.foregroundBusy.value)
    }

    @Test fun automaticUpdatesUseVerifiedInstalledOriginsAndPreserveRollbackOnBadBytes() = runBlocking<Unit> {
        gate.countDown()
        val first = install()
        envelope = publisher.publish(2)
        assertEquals(1, SourceAutoUpdater(registry, installer).run())
        val second = registry.installedSources().single()
        assertEquals(2L, second.versionCode)
        assertEquals(first.entrySha256, second.previousEntrySha256)
        assertEquals(0, SourceAutoUpdater(registry, installer).run())
        val kept = registry.rollbackSource(second.ownerKey, second.lifecycle, 7, 22, "armeabi-v7a")
        val visited = mutableListOf<String>()
        assertEquals(0, SourceAutoUpdater(registry, installer).run(kept.ownerKey, visited::add))
        assertEquals(listOf(kept.ownerKey), visited)
        assertEquals(kept, registry.installedSources().single())
        envelope = publisher.publish(3)
        publisher.artifacts.keys.filter { it.contains("/packages/") }.forEach { publisher.artifacts[it] = "bad-byte-fixture".toByteArray() }
        assertEquals(0, SourceAutoUpdater(registry, installer).run())
        assertEquals(kept, registry.installedSources().single())
        registry.remove(publisher.base)
        val requests = server.requestCount
        assertEquals(0, SourceAutoUpdater(registry, installer).run())
        assertEquals(requests, server.requestCount)
    }

    @Test fun automaticPassDoesNotInstallAnUnselectedOfferAndStaleLifecycleCannotCommit() = runBlocking<Unit> {
        gate.countDown()
        assertEquals(0, SourceAutoUpdater(registry, installer).run())
        assertTrue(registry.installedSources().isEmpty())
        val first = install()
        envelope = publisher.publish(2); registry.refresh(publisher.base)
        val next = registry.cached(publisher.base)!!.feed.packages.single()
        registry.uninstallSource(first.ownerKey, first.lifecycle)
        try {
            installer.install(publisher.base, next.identity, next.entrySha256, background = true, expectedInstallationLifecycle = first.lifecycle)
            fail("Stale background intent resurrected an uninstalled source")
        } catch (_: IllegalStateException) { }
        assertTrue(registry.installedSources().isEmpty())
    }

    @Test fun oneLogicalOwnerCannotStartDuplicateDownloadsAndExplicitCancellationLeavesNoPackage() = runBlocking<Unit> {
        val work = async { install() }
        val owner = withTimeout(5000) { installer.active.first { it.isNotEmpty() }.single() }
        assertTrue(withContext(Dispatchers.IO) { requested.await(5, TimeUnit.SECONDS) })
        try { install(); fail("Duplicate installation started") } catch (_: IllegalStateException) { }
        installer.cancel(owner)
        val failure = withTimeout(5000) { runCatching { work.await() }.exceptionOrNull() }
        assertTrue(failure is CancellationException)
        assertTrue(installer.active.value.isEmpty())
        assertTrue(registry.installedSources().isEmpty())
        gate.countDown()
        assertEquals(owner, install().ownerKey)
        assertEquals(1, registry.installedSources().size)
    }

    @Test fun callerCancellationReleasesAdmissionAndAChangedOfferDoesNotDownload() = runBlocking<Unit> {
        try { installer.install(publisher.base, source.identity, "0".repeat(64)); fail("Changed offer admitted") } catch (_: IllegalArgumentException) { }
        assertEquals(1, server.requestCount)
        val work = async { install() }
        withTimeout(5000) { installer.active.first { it.isNotEmpty() } }
        work.cancelAndJoin()
        assertTrue(installer.active.value.isEmpty())
        assertTrue(registry.installedSources().isEmpty())
        gate.countDown()
        assertTrue(install().active)
    }
}

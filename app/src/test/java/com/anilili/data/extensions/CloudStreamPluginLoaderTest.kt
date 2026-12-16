package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.utils.extractorApis
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Actual host lifetime/selection with JVM bytecode; Android DEX loading remains tester-owned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CloudStreamPluginLoaderTest {
    private lateinit var context: Context
    private lateinit var files: NativeExtensionFiles
    private lateinit var root: File
    private val prefix = "com.anilili.data.extensions.fixture.TrustedNativeFixturePlugin"
    private val packageOwner = "c".repeat(64)
    private val unrelated = object : MainAPI() {
        override var name = "Shared display name"
        override var mainUrl = "https://unrelated.example.invalid"
    }
    private fun prefs() = context.getSharedPreferences("native_fixture", Context.MODE_PRIVATE)

    @Before fun open() {
        context = RuntimeEnvironment.getApplication()
        files = NativeExtensionFiles(context)
        root = File(context.noBackupFilesDir, "native-extensions")
        prefs().edit().clear().putBoolean("valid", true).commit()
        com.anilili.data.extensions.fixture.NativeFixtureCapture.owner = null
        com.anilili.data.extensions.fixture.NativeFixtureCapture.settingsActivity = null
        APIHolder.allProviders.add(unrelated); APIHolder.addPluginMapping(unrelated)
    }
    @After fun clean() {
        com.anilili.data.extensions.fixture.NativeFixtureCapture.owner = null
        com.anilili.data.extensions.fixture.NativeFixtureCapture.settingsActivity = null
        assertTrue(APIHolder.allProviders.withLock { APIHolder.allProviders.any { it === unrelated } })
        assertFalse(APIHolder.allProviders.withLock { APIHolder.allProviders.any { it.javaClass.name.startsWith(prefix) } })
        assertFalse(APIHolder.apis.withLock { APIHolder.apis.any { it.javaClass.name.startsWith(prefix) } })
        assertFalse(extractorApis.withLock { extractorApis.any { it.javaClass.name.startsWith(prefix) } })
        APIHolder.allProviders.remove(unrelated); APIHolder.removePluginMapping(unrelated)
        root.listFiles()?.forEach { assertTrue(it.delete()) }
        if (root.exists()) assertTrue(root.delete())
    }

    private suspend fun archive(resources: Boolean = false): CloudStreamArchive {
        val bytes = ByteArrayOutputStream().also { output ->
            JarOutputStream(output).use { jar ->
                for ((path, content) in nativeFixtureClasses(javaClass.classLoader!!, prefix)) {
                    jar.putNextEntry(JarEntry(path))
                    jar.write(content)
                    jar.closeEntry()
                }
                jar.putNextEntry(JarEntry("manifest.json"))
                jar.write("""{"pluginClassName":"$prefix","version":7,"requiresResources":$resources}""".toByteArray())
                jar.closeEntry()
            }
        }.toByteArray()
        val artifact = NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes))
        files.stage(artifact) { bytes.inputStream() }.use { files.commit(it) }
        return CloudStreamArchive.inspect(files, artifact, prefix, 7)
    }

    private fun loader(): CloudStreamPluginLoader = CloudStreamPluginLoader(files, context,
        classLoader = { file, parent ->
            object : URLClassLoader(arrayOf(file.toURI().toURL()), parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
                    return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
        }, resources = { owner, _ -> owner.resources })

    private suspend fun current() { check(prefs().getBoolean("valid", false)) { "fixture authority retired" } }

    @Test fun nativeHostAdaptationsRetainTheirPinnedProvenance() {
        val receipt = Json.parseToJsonElement(File("src/main/assets/extensions/PREDECESSOR.json").readText()).jsonObject
        val ports = receipt.getValue("nativeEnginePorts").jsonArray.filter {
            it.jsonObject.getValue("target").jsonPrimitive.content in setOf(
                "app/src/main/java/com/anilili/data/extensions/CloudStreamArchive.kt",
                "app/src/main/java/com/anilili/data/extensions/CloudStreamPluginLoader.kt")
        }
        assertEquals(2, ports.size)
        for (raw in ports) {
            val row = raw.jsonObject
            assertEquals("15a7c68803c3f3cf6d9ba4e58975daf8929fd147", row.getValue("upstreamBlob").jsonPrimitive.content)
            val target = row.getValue("target").jsonPrimitive.content.removePrefix("app/")
            assertEquals(row.getValue("adaptedSha256").jsonPrimitive.content, extensionSha256(File(target).readBytes()))
        }
    }

    @Test fun verifiedBundleSelectsExactProviderAndCleansAllOwnedRegistrations() = runBlocking<Unit> {
        loader().withPlugin(archive(), packageOwner, context, ::current) { loaded ->
            val first = loaded.source("$prefix\$First", "Shared display name", "https://first.example.invalid")
            assertNotSame(javaClass.classLoader, first.javaClass.classLoader)
            assertTrue(first.search("fixture-query")!!.isEmpty())
            assertTrue(runCatching { loaded.source("$prefix\$First", "Shared display name", "https://second.example.invalid") }.isFailure)
            assertTrue(runCatching { loaded.source("missing.Provider", "Shared display name", unrelated.mainUrl) }.isFailure)
        }
        assertEquals(1, prefs().getInt("unloads", 0))
    }

    @Test fun resourceBindingPrecedesThePluginLoad() = runBlocking<Unit> {
        prefs().edit().putBoolean("needs_resources", true).commit()
        loader().withPlugin(archive(resources = true), packageOwner, context, ::current) { loaded ->
            assertNotNull(loaded.source("$prefix\$First", "Shared display name", "https://first.example.invalid"))
        }
        assertEquals(1, prefs().getInt("unloads", 0))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun nativeSettingsGetTheActualActivityAndCannotRunAfterScopeRetires() = runBlocking<Unit> {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            prefs().edit().putBoolean("settings_ui", true).commit()
            lateinit var escaped: CloudStreamPluginLoader.Loaded
            loader().withPlugin(archive(resources = true), packageOwner, context, ::current) { loaded ->
                escaped = loaded
                loaded.openSettings(activity.get())
                assertSame(activity.get(), com.anilili.data.extensions.fixture.NativeFixtureCapture.settingsActivity)
                assertEquals(1, prefs().getInt("settings_opened", 0))
            }
            assertEquals(1, prefs().getInt("unloads", 0))
            assertTrue(runCatching { escaped.openSettings(activity.get()) }.isFailure)
            assertTrue(runCatching { escaped.source("$prefix\$First", "Shared display name", "https://first.example.invalid") }.isFailure)
            assertEquals(1, prefs().getInt("settings_opened", 0))
            prefs().edit().putBoolean("throw_settings", true).commit()
            assertTrue(runCatching {
                loader().withPlugin(archive(), packageOwner, context, ::current) { it.openSettings(activity.get()) }
            }.isFailure)
            assertEquals(2, prefs().getInt("unloads", 0))
        } finally { activity.pause().stop().destroy(); Dispatchers.resetMain() }
    }

    @Test fun partialLoadFailureAndLostAuthorityCannotPublishAProvider() = runBlocking<Unit> {
        val archive = archive()
        for (scenario in listOf("throw_load", "invalidate_on_load")) {
            prefs().edit().clear().putBoolean("valid", true).putBoolean(scenario, true).commit()
            var published = false
            assertTrue(runCatching {
                loader().withPlugin(archive, packageOwner, context, ::current) { published = true }
            }.isFailure)
            assertFalse(published); assertEquals(1, prefs().getInt("unloads", 0))
            assertFalse(APIHolder.allProviders.withLock { APIHolder.allProviders.any { it.javaClass.name.startsWith(prefix) } })
        }
    }

    @Test fun retiredAuthorityBlocksBothInitializationAndComputedResults() = runBlocking<Unit> {
        val archive = archive()
        var created = false
        val forbidden = CloudStreamPluginLoader(files, context, classLoader = { _, _ -> created = true; error("must not initialize") })
        prefs().edit().putBoolean("valid", false).commit()
        assertTrue(runCatching { forbidden.withPlugin(archive, packageOwner, context, ::current) {} }.isFailure)
        assertFalse(created)
        prefs().edit().putBoolean("valid", true).commit()
        var computed = false
        assertTrue(runCatching {
            loader().withPlugin(archive, packageOwner, context, ::current) {
                computed = true; prefs().edit().putBoolean("valid", false).commit(); "must not publish"
            }
        }.isFailure)
        assertTrue(computed); assertEquals(1, prefs().getInt("unloads", 0))
    }

    @Test fun cancellationAndUnloadFailureStillRetireOnlyThisBundle() = runBlocking<Unit> {
        val archive = archive()
        val entered = CompletableDeferred<Unit>()
        val task = launch {
            loader().withPlugin(archive, packageOwner, context, ::current) { entered.complete(Unit); awaitCancellation() }
        }
        withTimeout(5000) { entered.await() }; task.cancelAndJoin()
        assertEquals(1, prefs().getInt("unloads", 0))
        prefs().edit().putBoolean("throw_unload", true).commit()
        assertTrue(runCatching { loader().withPlugin(archive, packageOwner, context, ::current) {} }.isFailure)
        assertEquals(2, prefs().getInt("unloads", 0))
    }

    @Test fun tamperedCodeOrParentClassSubstitutionNeverRunsThePlugin() = runBlocking<Unit> {
        val archive = archive()
        val parentOnly = CloudStreamPluginLoader(files, context, classLoader = { _, parent -> object : ClassLoader(parent) {} })
        assertTrue(runCatching { parentOnly.withPlugin(archive, packageOwner, context, ::current) {} }.isFailure)
        assertEquals(0, prefs().getInt("unloads", 0))
        val file = files.verifiedFile(archive.artifact)
        assertTrue(file.setWritable(true)); file.writeBytes(ByteArray(archive.artifact.bytes.toInt()))
        assertTrue(file.setReadOnly())
        assertTrue(runCatching { loader().withPlugin(archive, packageOwner, context, ::current) {} }.isFailure)
        assertEquals(0, prefs().getInt("unloads", 0))
    }

    @Test fun constructorSdkClassesAndDuplicateExistingObjectsRestoreExactRegistryOnSuccessOrFailure() = runBlocking<Unit> {
        val archive = archive()
        val providers = APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
        val mapped = APIHolder.apis.withLock { APIHolder.apis.toList() }
        val map = APIHolder.apiMap?.toMap()
        val extractors = extractorApis.withLock { extractorApis.toList() }
        val owners = (providers + mapped).map { it.sourcePlugin }
        val extractorOwners = extractors.map { it.sourcePlugin }
        for (constructorFailure in listOf(false, true)) {
            prefs().edit().putBoolean("constructor_parent", true).putBoolean("throw_constructor", constructorFailure).commit()
            val result = runCatching { loader().withPlugin(archive, packageOwner, context, ::current) {} }
            assertEquals(constructorFailure, result.isFailure)
            val after = APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
            val afterMapped = APIHolder.apis.withLock { APIHolder.apis.toList() }
            val afterExtractors = extractorApis.withLock { extractorApis.toList() }
            assertEquals(providers.size, after.size); providers.zip(after).forEach { (a, b) -> assertSame(a, b) }
            assertEquals(mapped.size, afterMapped.size); mapped.zip(afterMapped).forEach { (a, b) -> assertSame(a, b) }
            assertEquals(extractors.size, afterExtractors.size); extractors.zip(afterExtractors).forEach { (a, b) -> assertSame(a, b) }
            assertEquals(owners, (providers + mapped).map { it.sourcePlugin })
            assertEquals(extractorOwners, extractors.map { it.sourcePlugin }); assertEquals(map, APIHolder.apiMap)
        }
    }

    @Test fun unloadedOrFailedConstructorCannotRegisterAgainThroughSdkEvenInsideAnotherOwnedCall() = runBlocking<Unit> {
        val archive = archive()
        prefs().edit().putBoolean("capture_owner", true).commit()
        loader().withPlugin(archive, packageOwner, context, ::current) {}
        val retired = requireNotNull(com.anilili.data.extensions.fixture.NativeFixtureCapture.owner)
        val providerCount = APIHolder.allProviders.size; val extractorCount = extractorApis.size
        assertTrue(runCatching { retired.registerMainAPI(object : MainAPI() {}) }.isFailure)
        assertTrue(runCatching { retired.registerExtractorAPI(com.lagradost.cloudstream3.extractors.Mediafire()) }.isFailure)
        loader().withPlugin(archive, packageOwner, context, ::current) {
            assertTrue(runCatching { retired.registerMainAPI(object : MainAPI() {}) }.isFailure)
            val active = requireNotNull(com.anilili.data.extensions.fixture.NativeFixtureCapture.owner)
            val failure = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val worker = Thread { failure.set(runCatching { active.registerMainAPI(object : MainAPI() {}) }.isFailure) }
            worker.start(); worker.join(5000); assertFalse(worker.isAlive); assertEquals(true, failure.get())
        }
        prefs().edit().putBoolean("constructor_parent", true).putBoolean("throw_constructor", true).commit()
        assertTrue(runCatching { loader().withPlugin(archive, packageOwner, context, ::current) {} }.isFailure)
        val failed = requireNotNull(com.anilili.data.extensions.fixture.NativeFixtureCapture.owner)
        assertNull(failed.filename)
        assertTrue(runCatching { failed.registerMainAPI(object : MainAPI() {}) }.isFailure)
        assertEquals(providerCount, APIHolder.allProviders.size); assertEquals(extractorCount, extractorApis.size)
    }

    @Test fun sdkRegistrationIsBoundedBeforePublicationAndRetiresBeforeRestoringTheRegistry() = runBlocking<Unit> {
        prefs().edit().putBoolean("capture_owner", true).commit()
        val before = APIHolder.allProviders.size; val beforeExtractors = extractorApis.size
        loader().withPlugin(archive(), packageOwner, context, ::current) {
            val plugin = requireNotNull(com.anilili.data.extensions.fixture.NativeFixtureCapture.owner)
            repeat(126) { plugin.registerMainAPI(object : MainAPI() {}) }
            assertTrue(runCatching { plugin.registerMainAPI(object : MainAPI() {}) }.isFailure)
            repeat(255) { plugin.registerExtractorAPI(com.lagradost.cloudstream3.extractors.Mediafire()) }
            assertTrue(runCatching { plugin.registerExtractorAPI(com.lagradost.cloudstream3.extractors.Mediafire()) }.isFailure)
        }
        assertEquals(before, APIHolder.allProviders.size); assertEquals(beforeExtractors, extractorApis.size)
    }

    @Test fun inFlightOwnedSdkMutationDrainsBeforeSnapshotRestore() = runBlocking<Unit> {
        prefs().edit().putBoolean("capture_owner", true).commit()
        val archive = archive(); val before = APIHolder.allProviders.size
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val actionDone = CompletableDeferred<Unit>()
        val detachedOwner = SupervisorJob(); var mutation: Deferred<Unit>? = null
        val loading = async(Dispatchers.Default) {
            loader().withPlugin(archive, packageOwner, context, ::current) {
                val plugin = requireNotNull(com.anilili.data.extensions.fixture.NativeFixtureCapture.owner)
                mutation = CoroutineScope(currentCoroutineContext() + detachedOwner).async(Dispatchers.IO) {
                    plugin.registerMainAPI(object : MainAPI() {
                        override var name = "Draining fixture"
                            get() { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)); return field }
                    })
                }
                check(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                actionDone.complete(Unit)
            }
        }
        try {
            withTimeout(5000) { actionDone.await() }
            assertFalse(loading.isCompleted)
            release.countDown()
            withTimeout(5000) { loading.await(); requireNotNull(mutation).await() }
            assertEquals(before, APIHolder.allProviders.size)
        } finally {
            release.countDown(); detachedOwner.cancel()
            withContext(NonCancellable) { loading.cancelAndJoin(); mutation?.cancelAndJoin() }
        }
    }
}

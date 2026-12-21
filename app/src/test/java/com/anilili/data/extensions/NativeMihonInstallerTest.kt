package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.storage.MediaDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.*
import eu.kanade.tachiyomi.source.model.SManga
import com.anilili.data.extensions.fixture.MihonFixtureCapture
import uy.kohesive.injekt.api.get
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

/** Real staging/consent/child-JVM factory/group flow; synthetic APK metadata, no ART/signature claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativeMihonInstallerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefix = "com.anilili.data.extensions.fixture.TrustedMihonFixtureFactory"
    private val repo = "https://repository.example/index.json"
    private val pkg = "fixture.comics"
    private val packageKey get() = mihonPackageKey(repo, pkg)
    private var profile = "viewer"
    private var loads = 0
    private var downloads = 0
    private var version = 7
    private var defaultBytes: ByteArray? = null
    private var onDefaultDownload: () -> Unit = {}
    private lateinit var admission: SourcePackageInstaller
    private lateinit var database: MediaDatabase
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var packages: NativePackageStore
    private lateinit var installer: NativePackageInstaller
    private lateinit var files: NativeExtensionFiles
    private lateinit var mihonLoader: MihonPluginLoader
    private lateinit var mihonInspector: MihonArchiveInspector
    private lateinit var repository: NativeMihonRepositoryState
    private lateinit var offer: NativeMihonOfferState
    private val calls = OkHttpClient.Builder().addInterceptor { chain ->
        downloads++
        if (defaultBytes != null) { assertFalse(admission.foregroundBusy.value); onDefaultDownload() }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body((defaultBytes ?: archive(version)).toResponseBody()).build()
    }.build()

    @Before fun open() = runBlocking<Unit> {
        MihonFixtureCapture.searchEntered = null; MihonFixtureCapture.searchGate = null
        MihonFixtureCapture.imageEntered = null; MihonFixtureCapture.imageGate = null
        MihonFixtureCapture.imageBytes = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
        MihonFixtureCapture.imageRequests.clear(); MihonFixtureCapture.imageBodiesClosed.set(0); MihonFixtureCapture.imageUrlsResolved.set(0)
        MihonFixtureCapture.imageRevision = 0; MihonFixtureCapture.reversePages = false
        MihonFixtureCapture.filtersEntered = null; MihonFixtureCapture.filtersGate = null; MihonFixtureCapture.filtersSeen.clear()
        MihonFixtureCapture.pagesEntered = null; MihonFixtureCapture.pagesGate = null
        context.deleteDatabase("mihon-installer.db")
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        database = MediaDatabase(context, "mihon-installer.db"); registry = ExtensionRepositoryRegistry(database)
        preferences = NativeSourcePreferences(context) { profile }; packages = registry.nativePackages(preferences)
        files = NativeExtensionFiles(context)
        repository = registry.addMihonRepository(catalog(), 0)
        offer = registry.reviewMihonOffer(repository, description().offerKey)
        mihonLoader = MihonPluginLoader(files, context, classLoader = { file, parent ->
            loads++
            object : URLClassLoader(arrayOf(file.toURI().toURL()), parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
                    return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
        })
        mihonInspector = MihonArchiveInspector(context, { file ->
            val code = ZipFile(file).use { zip -> zip.getInputStream(zip.getEntry("AndroidManifest.xml")).bufferedReader().use { it.readText().toInt() } }
            MihonApkMetadata(pkg, code.toLong(), "1.6.$code", null, true, prefix, 0, 22, null, listOf("c".repeat(64)))
        })
        admission = SourcePackageInstaller(registry, true, 7, 22, "armeabi-v7a")
        installer = NativePackageInstaller(registry, packages, admission,
            preferences, files, NativePackageClient(files, calls), CloudStreamPluginLoader(files, context),
            mihonLoader = mihonLoader, mihonInspector = mihonInspector) { profile }
    }
    @After fun close() {
        preferences.pause(); database.close(); context.deleteDatabase("mihon-installer.db")
        com.anilili.data.extensions.fixture.MihonFixtureCapture.application = null
        MihonFixtureCapture.searchEntered = null; MihonFixtureCapture.searchGate = null
        MihonFixtureCapture.imageEntered = null; MihonFixtureCapture.imageGate = null; MihonFixtureCapture.imageBytes = byteArrayOf()
        MihonFixtureCapture.imageRevision = 0; MihonFixtureCapture.reversePages = false
        MihonFixtureCapture.filtersEntered = null; MihonFixtureCapture.filtersGate = null; MihonFixtureCapture.filtersSeen.clear()
        MihonFixtureCapture.pagesEntered = null; MihonFixtureCapture.pagesGate = null
        val root = File(context.noBackupFilesDir, "native-extensions")
        root.listFiles()?.forEach { assertTrue(it.delete()) }; if (root.exists()) assertTrue(root.delete())
        calls.dispatcher.cancelAll(); calls.connectionPool.evictAll()
    }
    private fun archive(code: Int): ByteArray = ByteArrayOutputStream().also { output -> JarOutputStream(output).use { jar ->
        for ((path, content) in nativeFixtureClasses(javaClass.classLoader!!, prefix)) {
            jar.putNextEntry(JarEntry(path)); jar.write(content); jar.closeEntry()
        }
        jar.putNextEntry(JarEntry("AndroidManifest.xml")); jar.write(code.toString().toByteArray()); jar.closeEntry()
        jar.putNextEntry(JarEntry("classes.dex")); jar.write("synthetic-not-DEX".toByteArray()); jar.closeEntry()
    } }.toByteArray()
    private fun description() = MihonExtensionOffer(repo, pkg, "Fixture Comics", version, "1.6.$version", "1.6",
        "https://packages.example/fixture-$version.apk", null, "unknown-conservative",
        extensionSha256("offer:$version".toByteArray()), listOf("9007199254740993", "9007199254740994").map {
            MihonSourceOffer(it, "Fixture", "en", null)
        })
    private fun catalog() = MihonRepositoryCatalog(repo, "Fixture", extensionSha256("catalog:$version".toByteArray()), listOf(description()))
    private suspend fun refresh() {
        repository = registry.refreshMihonRepository(repository, catalog())
        offer = registry.reviewMihonOffer(repository, description().offerKey)
    }

    private fun defaults(): NativeDefaultCatalog {
        val bytes = archive(version).also { defaultBytes = it }
        val archive = MihonArchive(NativeExtensionArtifact(bytes.size.toLong(), extensionSha256(bytes)), pkg, version,
            "1.6.$version", MihonLibraryVersion(1, 6), listOf(prefix), false, 22, null, listOf("c".repeat(64)))
        return NativeDefaultCatalog.parse(extensionCanonical(buildJsonObject {
            put("format", "anilife.native-defaults.v1"); put("provenance", JsonObject(emptyMap()))
            put("packages", JsonArray(listOf(buildJsonObject {
                put("offer", MihonRepositoryCodec.offer(description())); put("archive", MihonArchiveCodec.encode(archive))
            })))
        }))
    }
    private suspend fun setupDefaults(catalog: NativeDefaultCatalog, sdk: Int = 35, current: () -> Unit = {}) =
        NativeDefaultSetup(catalog, registry, packages, installer, sdk, profile, current).run()

    @Test fun shippedDefaultsUseBackgroundAdmissionKeepLiveCatalogAndInitializeEachProfileOnlyOnce() = runBlocking<Unit> {
        val catalog = defaults()
        version = 8; refresh(); version = 7
        assertEquals(SourceDefaultSetupResult(1, 0, 0, 0), setupDefaults(catalog))
        assertEquals(8, registry.mihonOffers(repo).single().versionCode)
        assertEquals(7, packages.parent(packageKey)!!.currentCode!!.nativeVersion)
        val ids = packages.installedSources(profile).map { it.source.sourceId }.toSet()
        val firstDownloads = downloads
        assertEquals(SourceDefaultSetupResult(0, 1, 0, 0), setupDefaults(catalog))
        assertEquals(firstDownloads, downloads)
        profile = "other"
        assertEquals(SourceDefaultSetupResult(1, 0, 0, 0), setupDefaults(catalog))
        assertEquals(ids, packages.installedSources(profile).map { it.source.sourceId }.toSet())
        assertFalse(admission.foregroundBusy.value)
        packages.uninstall(packages.parent(packageKey)!!)
        assertEquals(SourceDefaultSetupResult(0, 1, 0, 0), setupDefaults(catalog))
        assertFalse(packages.parent(packageKey)!!.active)
    }

    @Test fun defaultsRespectRepositoryRemovalIncompatibilityAndChoiceChangesDuringDownload() = runBlocking<Unit> {
        val catalog = defaults()
        assertEquals(SourceDefaultSetupResult(0, 0, 1, 0), setupDefaults(catalog, sdk = 21))
        assertEquals(0, downloads); assertEquals(0, loads)
        var enabled = true
        onDefaultDownload = { enabled = false }
        assertTrue(runCatching { setupDefaults(catalog, current = { check(enabled) }) }.isFailure)
        assertNull(packages.parent(packageKey)); assertEquals(0, loads)
        assertTrue(File(context.noBackupFilesDir, "native-extensions").listFiles()!!.isEmpty())
        enabled = true; onDefaultDownload = {}
        registry.removeMihonRepository(repository)
        val before = downloads
        assertEquals(SourceDefaultSetupResult(0, 1, 0, 0), setupDefaults(catalog))
        assertEquals(before, downloads); assertEquals(0, loads)
    }

    @Test fun releaseApprovalCannotCommitAfterRepositoryRemovalOrChangedOptOut() = runBlocking<Unit> {
        val catalog = defaults(); var enabled = true
        val approval = NativeDefaultApproval(catalog, catalog.entries.single(), repository.lifecycle) { check(enabled) }
        val discovery = installer.discoverApproved(installer.reviewDefault(approval))
        enabled = false
        assertTrue(runCatching { installer.commit(discovery) }.isFailure)
        assertNull(packages.parent(packageKey))
        enabled = true
        val next = installer.discoverApproved(installer.reviewDefault(approval))
        registry.removeMihonRepository(repository)
        assertTrue(runCatching { installer.commit(next) }.isFailure)
        assertNull(packages.parent(packageKey)); assertTrue(packages.installedSources(profile).isEmpty())
    }

    @Test fun defaultPinsRejectDifferentPublisherBeforeLoadingAndNeverDowngradeUserCode() = runBlocking<Unit> {
        val catalog = defaults()
        val original = catalog.entries.single()
        val archive = MihonArchiveCodec.encode(original.archive)
        val wrongPublisher = NativeDefaultCatalog.parse(extensionCanonical(buildJsonObject {
            put("format", "anilife.native-defaults.v1"); put("provenance", JsonObject(emptyMap()))
            put("packages", JsonArray(listOf(buildJsonObject {
                put("offer", MihonRepositoryCodec.offer(original.offer))
                put("archive", JsonObject(archive + ("signers" to JsonArray(listOf(JsonPrimitive("b".repeat(64)))))))
            })))
        }))
        assertEquals(SourceDefaultSetupResult(0, 0, 0, 1), setupDefaults(wrongPublisher))
        assertEquals(0, loads); assertNull(packages.parent(packageKey))
        defaultBytes = null; version = 8; refresh()
        val userInstalled = installer.approve(installer.review(offer))
        val before = downloads
        assertEquals(SourceDefaultSetupResult(0, 1, 0, 0), setupDefaults(catalog))
        assertEquals(before, downloads)
        assertEquals(userInstalled.currentCode!!.snapshotSha256, packages.parent(packageKey)!!.currentCode!!.snapshotSha256)
    }

    @Test fun anInvalidDefaultCannotBlockAnotherPackageAndMissingRepositoryBootstrapsWithoutARefresh() = runBlocking<Unit> {
        val original = defaults().entries.single()
        val badOffer = JsonObject(MihonRepositoryCodec.offer(original.offer) + ("package" to JsonPrimitive("fixture.missing")))
        val badArchive = JsonObject(MihonArchiveCodec.encode(original.archive) + ("package" to JsonPrimitive("fixture.missing")))
        val catalog = NativeDefaultCatalog.parse(extensionCanonical(buildJsonObject {
            put("format", "anilife.native-defaults.v1"); put("provenance", JsonObject(emptyMap()))
            put("packages", JsonArray(listOf(buildJsonObject { put("offer", badOffer); put("archive", badArchive) },
                buildJsonObject { put("offer", MihonRepositoryCodec.offer(original.offer)); put("archive", MihonArchiveCodec.encode(original.archive)) })))
        }))
        assertEquals(SourceDefaultSetupResult(1, 0, 0, 1), setupDefaults(catalog))
        assertEquals(2, downloads); assertEquals(1, loads)
        assertNull(packages.parent(mihonPackageKey(repo, "fixture.missing")))
        assertEquals(2, packages.installedSources(profile).size)
        val alternateRepo = "https://another-repository.example/index.json"
        val alternate = NativeDefaultCatalog.parse(extensionCanonical(buildJsonObject {
            put("format", "anilife.native-defaults.v1"); put("provenance", JsonObject(emptyMap()))
            put("packages", JsonArray(listOf(buildJsonObject {
                put("offer", JsonObject(MihonRepositoryCodec.offer(original.offer) + ("repository" to JsonPrimitive(alternateRepo))))
                put("archive", MihonArchiveCodec.encode(original.archive))
            })))
        }))
        assertNull(registry.mihonRepository(alternateRepo))
        assertEquals(SourceDefaultSetupResult(1, 0, 0, 0), setupDefaults(alternate))
        assertTrue(registry.mihonRepository(alternateRepo)!!.active)
        assertEquals(4, packages.installedSources(profile).size)
    }

    @Test fun byteReviewDoesNotExecuteAndDeclineRemovesTheStagedArchive() = runBlocking<Unit> {
        val review = installer.review(offer)
        assertEquals(0, loads); assertEquals(1, downloads); assertNull(packages.parent(packageKey))
        assertEquals("Fixture Comics", review.name); assertEquals("mihon", review.code.engine)
        assertNotNull(review.staged); review.close()
        assertTrue(File(context.noBackupFilesDir, "native-extensions").listFiles()!!.isEmpty())
        assertTrue(runCatching { installer.approve(review) }.isFailure); assertEquals(0, loads)
    }

    private fun sessions() = MihonSourceSessions(preferences, files, mihonLoader, mihonInspector) { expected ->
        val actual = packages.load(expected.profileId, expected.installation.ownerKey)
        check(actual.authoritySha256 == expected.authoritySha256)
        check(preferences.configuration(expected.profileId, expected.source.packageKey) == expected.configurationRevision)
    }
    private fun imageController(changes: MutableStateFlow<Int> = MutableStateFlow(0), enabled: () -> Boolean = { true }) =
        SourceSessionController(registry, true, 7, 22, "armeabi-v7a", profileId = { profile }, isEnabled = { enabled() },
            settings = { error("Native images used JS settings") }, preferenceChanges = changes,
            playing = MutableStateFlow(false), bootstrap = { error("Native images used JS bootstrap") },
            host = { error("Native images used JS transport") }, nativeRuntime = NativeSourceRuntime(packages, preferences, files,
                CloudStreamPluginLoader(files, context), mihonLoader, mihonInspector))

    private suspend fun imageUnit(controller: SourceSessionController): SourceMediaUnit {
        val owner = imageOwner()
        val catalogue = SourceCatalogRepository(controller)
        val item = catalogue.search(owner, "images", "title", 1).items.single()
        return requireNotNull(catalogue.detail(owner, "images", item).units).single()
    }
    private suspend fun imageOwner() = packages.installedSources(profile).single {
        (it.source.selector as NativeMihonSelector).declaredId == "9007199254740993"
    }.installation.ownerKey
    private suspend fun installImageSource(): NativeParentState {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("mihon_fixture", 0).edit().putString("mode", "images").commit() }
        return installer.approve(installer.review(offer))
    }

    @Test fun nativeFiltersRetainExactSubclassesDefaultsAndOriginalProfileUntilDisposed() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("mihon_fixture", 0).edit().putString("mode", "filters").commit() }
        val parent = installer.approve(installer.review(offer))
        val controller = imageController(); val catalogue = SourceCatalogRepository(controller); val owner = imageOwner()
        var options: SourceCatalogFilters? = null
        try {
            assertFalse("filters" in packages.load(profile, owner).source.capabilities) // legacy metadata is still accepted
            val filters = catalogue.filters(owner, "native-filters", profile).also { options = it }
            assertTrue(filters is MihonCatalogFilters)
            val draft = catalogue.filters(owner, "native-filter-draft", profile)
            try { assertTrue(runCatching { catalogue.filters(owner, "excess-filter-draft", profile) }.isFailure) }
            finally { draft.closeAndJoin() }
            catalogue.filters(owner, "replacement-filter-draft", profile).closeAndJoin()
            val application = requireNotNull(MihonFixtureCapture.application)
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isSuccess)
            val edited = buildJsonObject {
                put("f0", false); put("f1.in", buildJsonArray { add("0") }); put("f1.out", buildJsonArray { add("1") })
                put("f2", "2"); put("f3", "Edited author"); put("f4", "0:asc")
            }
            val selection = filters.select(edited, "query")
            catalogue.search(owner, "native-filters", "query", 1, filters = selection)
            assertEquals(buildJsonObject { put("published", false); put("format", 2); put("author", "Edited author")
                put("action", 1); put("romance", 2); put("sort", 0); put("ascending", true) }, MihonFixtureCapture.filtersSeen.last())
            assertTrue(runCatching { catalogue.search(owner, "native-filters", "filtered-failure", 1, filters = selection) }.isFailure)
            catalogue.search(owner, "native-filters", "query", 1, filters = filters.select(JsonObject(emptyMap()), "query"))
            assertEquals(buildJsonObject { put("published", true); put("format", 1); put("author", "Original author")
                put("action", 0); put("romance", 0); put("sort", 1); put("ascending", false) }, MihonFixtureCapture.filtersSeen.last())
            assertTrue(runCatching { catalogue.popular(owner, "native-filters", 1, filters = selection) }.isFailure)
            packages.uninstall(parent)
            assertTrue(runCatching { filters.validate() }.isFailure)
            filters.closeAndJoin()
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isFailure)
        } finally { options?.closeAndJoin(); controller.close() }
    }

    @Test fun cancellingLateNativeFilterMetadataDrainsItsActualWorkerWithoutReacquiringRetiredCode() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("mihon_fixture", 0).edit().putString("mode", "filters").commit() }
        installer.approve(installer.review(offer))
        val controller = imageController(); val owner = imageOwner()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        MihonFixtureCapture.filtersEntered = entered; MihonFixtureCapture.filtersGate = release
        val request = async { runCatching { SourceCatalogRepository(controller).filters(owner, "late-filter", profile) } }
        try {
            withTimeout(5000) { entered.await() }
            val application = requireNotNull(MihonFixtureCapture.application)
            val barrier = async { controller.pauseForProfileSwitch { preferences.pause() } }
            try {
                withTimeout(5000) { while (runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isSuccess) yield() }
                assertFalse(barrier.isCompleted)
            } finally { release.complete(Unit) }
            assertTrue(withTimeout(5000) { request.await() }.isFailure)
            withTimeout(5000) { barrier.await() }
        } finally { release.complete(Unit); controller.close() }
    }

    @Test fun lateNativePageListsCannotWaitForTheirOwnRetiredExecutionToJoin() = runBlocking<Unit> {
        installImageSource(); val controller = imageController()
        val unit = imageUnit(controller)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        MihonFixtureCapture.pagesEntered = entered; MihonFixtureCapture.pagesGate = release
        val request = async { runCatching { SourceCatalogRepository(controller).pages(imageOwner(), "late-pages", unit) } }
        try {
            withTimeout(5000) { entered.await() }
            val application = requireNotNull(MihonFixtureCapture.application)
            val barrier = async { controller.pauseForProfileSwitch { preferences.pause() } }
            try {
                withTimeout(5000) { while (runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isSuccess) yield() }
                assertFalse(barrier.isCompleted)
            } finally { release.complete(Unit) }
            assertTrue(withTimeout(5000) { request.await() }.isFailure)
            withTimeout(5000) { barrier.await() }
        } finally { release.complete(Unit); controller.close() }
    }

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    @Test fun configurableSourcesUseTheSameCheckedPrivateSettingsOwnerAndRetireUiCallbacks() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use {
            it.getSharedPreferences("mihon_fixture", 0).edit().putString("mode", "settings").commit()
            it.getSharedPreferences("source_9007199254740993", 0).edit().putString("existing", "original").commit()
        }
        val parent = installer.approve(installer.review(offer))
        val installed = packages.load(profile, imageOwner())
        assertTrue("settings" in installed.source.capabilities)
        assertTrue(packages.installedSources(profile).filter { it.source.ownerKey != installed.source.ownerKey }.all { "settings" !in it.source.capabilities })
        val namespace = nativeMihonCacheNamespace(profile, packageKey)
        val launch = NativeSettingsLaunch(requireNotNull(parent.currentCode), installed.source,
            nativeSettingsBrowserDomain(profile, packageKey), mihonCacheNamespace = namespace)
        assertEquals(namespace, NativeSettingsLaunch.decode(launch.encode()).mihonCacheNamespace)
        assertTrue(runCatching { NativeSettingsLaunch(launch.code, launch.source, launch.browserDomain) }.isFailure)
        val ui = newSingleThreadContext("comics-settings-fixture")
        var escaped: androidx.preference.EditTextPreference? = null
        try {
            withContext(ui) { if (android.os.Looper.myLooper() == null) android.os.Looper.prepare() }
            preferences.open(profile, packageKey, NativePreferencePurpose.USER_SETTINGS).use { local ->
                val before = local.stamp().configurationRevision
                val endpoint = NativeSettingsCheckedRpc(packages, installed, NativeSettingsPreferencesEndpoint(local) {})
                NativeSettingsPrivateContext(context, endpoint).use { remote ->
                    NativeSourceNetwork(NativeSettingsCookieAccess(remote, remote)).use { network ->
                        val archive = mihonInspector.installed(files, requireNotNull(launch.code.mihonArchive))
                        mihonLoader.withSettingsSources(archive, packageKey, remote, namespace, network,
                            { remote.requireCurrent() }) { loaded ->
                            loaded.withSource(installed.source) { api -> withContext(ui) {
                                val themed = androidx.appcompat.view.ContextThemeWrapper(remote, com.anilili.R.style.Theme_Anilife_SourcePreferences)
                                val manager = androidx.preference.PreferenceManager(themed)
                                val screen = MihonPreferenceScreen(api as eu.kanade.tachiyomi.source.ConfigurableSource,
                                    cc.anilife.mihon.runtime.MihonSourceBindings.callbackScope()).create(manager, themed)
                                val setting = screen.findPreference<androidx.preference.EditTextPreference>("setting")!!
                                escaped = setting
                                assertEquals("source_9007199254740993", manager.sharedPreferencesName)
                                assertEquals("original", setting.summary)
                                assertTrue(setting.callChangeListener("accepted")); setting.text = "accepted"
                                assertFalse(setting.callChangeListener("reject"))
                                assertEquals("accepted", remote.getSharedPreferences("source_9007199254740993", 0).getString("setting", null))
                                assertEquals("owned", remote.getSharedPreferences("source_9007199254740993", 0).getString("callback", null))
                                val cache = uy.kohesive.injekt.Injekt.get<android.app.Application>().cacheDir
                                assertEquals(File(File(context.cacheDir, "native-mihon-source"), namespace).canonicalFile, cache.canonicalFile)
                                assertFalse(context.getSharedPreferences("source_9007199254740993", 0).contains("setting"))
                            } }
                        }
                        assertTrue(local.stamp().configurationRevision > before)
                        assertTrue(runCatching { escaped!!.callChangeListener("retired") }.isFailure)
                    }
                }
            }
        } finally {
            withContext(ui) { android.os.Looper.myLooper()?.quit() }; ui.close()
        }
        assertTrue(runCatching { escaped!!.callChangeListener("another-profile") }.isFailure)
    }

    @Test fun nativePagesKeepOriginalObjectsPostRequestsOrderAndPrivateReaderLifetime() = runBlocking<Unit> {
        installImageSource(); val controller = imageController()
        var pages = emptyList<SourcePageImage>()
        try {
            val unit = imageUnit(controller)
            pages = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            assertEquals(2, pages.size); assertTrue(pages.all { it.native != null })
            val application = requireNotNull(MihonFixtureCapture.application)
            val images = SourceImageRepository(context, true, controller::requireCurrent,
                nativeContext = { error("Typed pages used raw native transport") }, broker = { error("Typed pages used HTTP fallback") })
            images.load(pages[0]).use { assertEquals(1, it.width); assertEquals(1, it.height) }
            images.load(pages[1]).use { assertEquals(1, it.width) }
            assertEquals(listOf("POST:/image/a:alpha", "POST:/image/b:beta"), MihonFixtureCapture.imageRequests.toList())
            assertEquals(1, MihonFixtureCapture.imageUrlsResolved.get()); assertEquals(2, MihonFixtureCapture.imageBodiesClosed.get())
            images.load(pages[0]).use { assertEquals(1, it.height) }
            assertEquals(2, MihonFixtureCapture.imageRequests.size)
            val ids = com.anilili.data.reading.sourcePageIds(pages)
            com.anilili.ui.sources.SourceImageReaderState(unit, false, pages, ids).closeAndJoin()
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isFailure)
            assertTrue(runCatching { images.load(pages[0]).close() }.isFailure)
            MihonFixtureCapture.imageRevision = 1; MihonFixtureCapture.reversePages = true
            val reopened = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            try {
                assertEquals(ids.reversed(), com.anilili.data.reading.sourcePageIds(reopened))
                assertNotEquals(sourcePageCacheKey(pages[0], requireNotNull(pages[0].authority)), sourcePageCacheKey(reopened.last(), requireNotNull(reopened.last().authority)))
                images.load(reopened.last()).use { assertEquals(1, it.width) }
                assertEquals(3, MihonFixtureCapture.imageRequests.size)
                assertEquals(1, MihonFixtureCapture.imageUrlsResolved.get())
            } finally { closeSourcePageResourcesAndJoin(reopened) }
            images.clearCache()
        } finally { closeSourcePageResourcesAndJoin(pages); controller.close() }
    }

    @Test fun cancellingNativeImageResolutionRetiresTheSdkAndDrainsPageResources() = runBlocking<Unit> {
        installImageSource(); val controller = imageController(); var pages = emptyList<SourcePageImage>()
        val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        MihonFixtureCapture.imageEntered = entered; MihonFixtureCapture.imageGate = gate
        try {
            val unit = imageUnit(controller)
            pages = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            val images = SourceImageRepository(context, true, controller::requireCurrent)
            val request = async { images.load(pages[0]).close() }
            withTimeout(10_000) { entered.await() }; request.cancelAndJoin()
            assertTrue(runCatching { pages[0].native!!.chapter.validate() }.isFailure)
            withTimeout(10_000) { closeSourcePageResourcesAndJoin(pages) }
            assertTrue(MihonFixtureCapture.imageRequests.isEmpty())
        } finally { gate.complete(Unit); closeSourcePageResourcesAndJoin(pages); controller.close() }
    }

    @Test fun disablingOrSwitchingProfileRevokesRetainedNativePagesAndCannotUseCachedBytes() = runBlocking<Unit> {
        installImageSource(); var enabled = true; val changes = MutableStateFlow(0)
        val controller = imageController(changes) { enabled }; var pages = emptyList<SourcePageImage>()
        try {
            val unit = imageUnit(controller)
            pages = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            val images = SourceImageRepository(context, true, controller::requireCurrent)
            images.load(pages[0]).close()
            val application = requireNotNull(MihonFixtureCapture.application)
            enabled = false; changes.value++
            withTimeout(10_000) { while (runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isSuccess) delay(10) }
            assertTrue(runCatching { images.load(pages[0]).close() }.isFailure)
            enabled = true; changes.value++
            val fresh = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            try {
                val previousApplication = requireNotNull(MihonFixtureCapture.application)
                com.anilili.ui.sources.SourceImageReaderState(unit, false, fresh).close()
                controller.pauseForProfileSwitch { preferences.pause() }; profile = "other"
                assertTrue(runCatching { previousApplication.getSharedPreferences("mihon_fixture", 0) }.isFailure)
                assertTrue(runCatching { images.load(fresh[0]).close() }.isFailure)
            } finally { closeSourcePageResourcesAndJoin(fresh) }
            images.clearCache()
        } finally { closeSourcePageResourcesAndJoin(pages); controller.close() }
    }

    @Test fun oversizedNativeImagesCloseTheirResponseAndUninstallRevokesTheReader() = runBlocking<Unit> {
        val parent = installImageSource(); val controller = imageController(); var pages = emptyList<SourcePageImage>()
        try {
            val unit = imageUnit(controller)
            pages = SourceCatalogRepository(controller).pages(imageOwner(), "images", unit)
            MihonFixtureCapture.imageBytes = ByteArray(MAX_SOURCE_IMAGE_BYTES + 1)
            val images = SourceImageRepository(context, true, controller::requireCurrent)
            assertTrue(runCatching { images.load(pages[1]).close() }.isFailure)
            assertEquals(1, MihonFixtureCapture.imageBodiesClosed.get())
            packages.uninstall(parent)
            assertTrue(runCatching { pages[0].native!!.chapter.validate() }.isFailure)
            assertTrue(runCatching { images.load(pages[0]).close() }.isFailure)
            images.clearCache()
        } finally { closeSourcePageResourcesAndJoin(pages); controller.close() }
    }
    private suspend fun popular(lease: MihonSourceSessions.Lease, installed: NativeInstalledPackage): SManga =
        lease.execute({}, { execution -> execution.loaded.withSource(installed.source) { it.getPopularManga(1).mangas.single() } })

    @Test fun retainedFactoryScopePreservesInstancesAndOnlyTheLastOwnerRetiresItsBindings() = runBlocking<Unit> {
        installer.approve(installer.review(offer))
        val installed = packages.installedSources(profile)
        val first = packages.load(profile, installed[0].installation.ownerKey)
        val second = packages.load(profile, installed[1].installation.ownerKey)
        val sessions = sessions(); val one = sessions.acquire(first); val two = sessions.acquire(second)
        try {
            val before = loads
            assertEquals(1, popular(one, first).memo.getValue("calls").jsonPrimitive.int)
            val application = requireNotNull(MihonFixtureCapture.application)
            assertEquals(2, popular(one, first).memo.getValue("calls").jsonPrimitive.int)
            assertEquals(1, popular(two, second).memo.getValue("calls").jsonPrimitive.int)
            assertEquals(before + 1, loads)
            one.close()
            assertEquals(2, popular(two, second).memo.getValue("calls").jsonPrimitive.int)
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0).getString("label", "Fixture") }.isSuccess)
            two.close()
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0).getString("label", "Fixture") }.isFailure)
        } finally { one.close(); two.close() }
    }

    @Test fun aSourceFailureDoesNotPoisonThePackageAndProfileRetirementCannotBorrowReplacementBindings() = runBlocking<Unit> {
        installer.approve(installer.review(offer))
        val installed = packages.load(profile, packages.installedSources(profile).first().installation.ownerKey)
        val sessions = sessions(); val old = sessions.acquire(installed)
        try {
            popular(old, installed)
            val previousApplication = requireNotNull(MihonFixtureCapture.application)
            assertTrue(runCatching { old.execute({}, { execution -> execution.loaded.withSource(installed.source) {
                it.getSearchManga(1, "fixture-failure", it.getFilterList())
            } }) }.isFailure)
            assertTrue(old.current); assertEquals(2, popular(old, installed).memo.getValue("calls").jsonPrimitive.int)
            preferences.pause(); profile = "other"; preferences.resume()
            assertTrue(runCatching { previousApplication.getSharedPreferences("mihon_fixture", 0) }.isFailure)
            profile = "viewer"
            val replacement = sessions.acquire(installed)
            try {
                assertEquals(1, popular(replacement, installed).memo.getValue("calls").jsonPrimitive.int)
                old.close()
                assertEquals(2, popular(replacement, installed).memo.getValue("calls").jsonPrimitive.int)
                assertTrue(runCatching { previousApplication.getSharedPreferences("mihon_fixture", 0) }.isFailure)
            } finally { replacement.close() }
        } finally { old.close() }
    }

    @Test fun cancellingTheActualSdkCallRetiresItsPackageContextAndDrainsItsOriginalWorker() = runBlocking<Unit> {
        installer.approve(installer.review(offer))
        val installed = packages.load(profile, packages.installedSources(profile).first().installation.ownerKey)
        val lease = sessions().acquire(installed)
        val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>()
        MihonFixtureCapture.searchEntered = entered; MihonFixtureCapture.searchGate = gate
        try {
            val request = async { lease.execute({}, { execution -> execution.loaded.withSource(installed.source) {
                it.getSearchManga(1, "blocked", it.getFilterList())
            } }) }
            withTimeout(10_000) { entered.await() }
            val application = requireNotNull(MihonFixtureCapture.application)
            request.cancelAndJoin()
            assertFalse(lease.current)
            assertTrue(runCatching { application.getSharedPreferences("mihon_fixture", 0) }.isFailure)
            withTimeout(10_000) { lease.close() }
        } finally { gate.complete(Unit); lease.close(); MihonFixtureCapture.searchEntered = null; MihonFixtureCapture.searchGate = null }
    }

    @Test fun pendingRediscoveryRetiresLiveSdkAndKeepsOnlyItsPackageFrozenThroughTheChoiceDialog() = runBlocking<Unit> {
        val parent = installer.approve(installer.review(offer))
        val installed = packages.load(profile, packages.installedSources(profile).first().installation.ownerKey)
        val sessions = sessions(); val lease = sessions.acquire(installed)
        val other = preferences.open(profile, "d".repeat(64))
        try {
            popular(lease, installed)
            val oldApplication = requireNotNull(MihonFixtureCapture.application)
            val discovery = withTimeout(10_000) { installer.rediscoverInstalled(installer.reviewInstalled(parent)) }
            try {
                assertFalse(lease.current)
                assertTrue(runCatching { oldApplication.getSharedPreferences("mihon_fixture", 0) }.isFailure)
                assertTrue(runCatching { preferences.open(profile, packageKey).close() }.isFailure)
                assertTrue(other.getSharedPreferences("unrelated", 0).edit().putString("value", "preserved").commit())
            } finally { discovery.cancel() }
            preferences.open(profile, packageKey).use { it.requireCurrent() }
            assertEquals("preserved", other.getSharedPreferences("unrelated", 0).getString("value", null))
            val second = installer.rediscoverInstalled(installer.reviewInstalled(requireNotNull(packages.parent(packageKey))))
            installer.commit(second)
            preferences.open(profile, packageKey).use { it.requireCurrent() }
            assertEquals(2, packages.installedSources(profile).size)
            assertTrue(runCatching { oldApplication.getSharedPreferences("mihon_fixture", 0) }.isFailure)
        } finally { lease.close(); other.close() }
    }

    @Test fun uninstallRevokesRetainedSdkContextsButKeepsSourceSettingsAndUnrelatedPackages() = runBlocking<Unit> {
        val parent = installer.approve(installer.review(offer))
        val installed = packages.load(profile, packages.installedSources(profile).first().installation.ownerKey)
        val lease = sessions().acquire(installed)
        val other = preferences.open(profile, "d".repeat(64))
        try {
            popular(lease, installed)
            val application = requireNotNull(MihonFixtureCapture.application)
            application.getSharedPreferences("retained", 0).edit().putString("value", "source settings").commit()
            packages.uninstall(parent)
            assertFalse(lease.current)
            assertTrue(runCatching { application.getSharedPreferences("retained", 0) }.isFailure)
            assertTrue(other.getSharedPreferences("unrelated", 0).edit().putBoolean("alive", true).commit())
            preferences.open(profile, packageKey).use {
                assertEquals("source settings", it.getSharedPreferences("retained", 0).getString("value", null))
            }
        } finally { lease.close(); other.close() }
    }

    @Test fun approvedComicsUseNativeControllerCatalogueAndExactLibraryProgressWithoutJs() = runBlocking<Unit> {
        val parent = installer.approve(installer.review(offer))
        val installed = packages.installedSources(profile).first().installation
        val owner = installed.ownerKey
        val controller = SourceSessionController(registry, true, 7, 22, "armeabi-v7a",
            profileId = { profile }, isEnabled = { true }, settings = { error("Comics used signed JS settings") },
            preferenceChanges = MutableStateFlow(0), playing = MutableStateFlow(false), bootstrap = { error("Comics used JS bootstrap") },
            host = { error("Comics used JS host") }, nativeRuntime = NativeSourceRuntime(packages, preferences, files,
                CloudStreamPluginLoader(files, context), mihonLoader, mihonInspector))
        try {
            val beforeInventory = loads
            assertEquals(2, controller.installedSources(profile).size); assertEquals(beforeInventory, loads)
            val catalogue = SourceCatalogRepository(controller)
            val sections = catalogue.homeSections(owner, "comics-route")
            assertEquals(listOf("Popular"), sections.map { it.label })
            assertTrue(EXTENSION_HASH.matches(sections.single().id))
            assertEquals("Fixture", catalogue.popular(owner, "comics-route", 2, section = sections.single()).items.single().title)
            val item = catalogue.search(owner, "comics-route", "query", 1).items.single()
            val details = catalogue.detail(owner, "comics-route", item)
            assertEquals(item.ref.target, details.item.ref.target); assertEquals("Owned source details", details.description)
            val unit = catalogue.units(owner, "comics-route", details.item).single()
            assertEquals("1.5", unit.ordinal)
            assertEquals("/manga/1", MihonCatalogLocator.chapter(packages.load(profile, owner).source, unit.locator).memo.getValue("manga").jsonPrimitive.content)
            val authority = controller.resourceAuthority(installed, profile, requireNotNull(item.configurationSha256))
            com.anilili.data.privacy.IncognitoMode.init(context)
            check(com.anilili.data.privacy.IncognitoMode.set(false))
            val account = database.accountScope(profile)
            val library = com.anilili.data.library.SourceLibraryStore(context, database)
            library.save(account, installed, item, "CURRENT")
            val history = requireNotNull(library.prepareHistory(account, installed, item, unit, false))
            val progress = com.anilili.data.reading.ReadingProgressStore(database)
            val origin = progress.captureProgressOrigin(account)
            val pageIds = com.anilili.data.reading.sourcePageIds((1..3).map {
                SourcePageImage("https://images.example/$it", Headers.Builder().build())
            })
            progress.save(profile, item.ref, unit.unitId, 1, 3, false, pageFraction = 0.42, pageId = pageIds[1],
                account = account, history = history, origin = origin)
            assertEquals(1 to 0.42, progress.imageResume(profile, item.ref, unit.unitId, pageIds))
            val saved = requireNotNull(library.open(account, item.ref))
            assertEquals(owner, saved.ownerKey); assertEquals(unit.unitId, saved.unitId)
            assertEquals(item.locator, saved.item.locator)
            profile = "other"
            assertTrue(controller.installedSources(profile).isEmpty())
            assertTrue(runCatching { catalogue.detail(owner, "comics-route", item) }.isFailure)
            profile = "viewer"
            packages.uninstall(parent)
            assertTrue(controller.installedSources(profile).isEmpty())
            assertTrue(runCatching { controller.requireCurrent(authority) }.isFailure)
            assertTrue(runCatching { catalogue.search(owner, "comics-route", "query", 1) }.isFailure)
            assertEquals(unit.unitId, library.open(account, item.ref)!!.unitId)
            assertEquals(1 to 0.42, progress.imageResume(profile, item.ref, unit.unitId, pageIds))
        } finally { controller.close() }
    }

    @Test fun actualFactoryUsesDeclaredIdsWithoutDuplicateClassChoicesOrLostVersionNames() = runBlocking<Unit> {
        val discovery = installer.discoverApproved(installer.review(offer))
        assertEquals(1, loads); assertTrue(packages.installedSources(profile).isEmpty())
        assertTrue(discovery.discovery.requiredChoices.isEmpty())
        assertTrue(runCatching { discovery.discovery.finish(mapOf("invented" to "identity")) }.isFailure)
        val parent = installer.commit(discovery)
        assertEquals("mihon", parent.currentCode!!.engine)
        val installed = packages.installedSources(profile)
        assertEquals(2, installed.size); assertEquals(2, installed.map { it.source.ownerKey }.distinct().size)
        assertEquals(setOf("9007199254740993", "9007199254740994"), installed.map { (it.source.selector as NativeMihonSelector).declaredId }.toSet())
        assertTrue(installed.all { it.source.nativeVersionName == "1.6.7" && it.source.visibility == "unknown-conservative" })
        assertEquals(1, loads); assertEquals(1, downloads)
    }

    @Test fun staleRepositoryAndChangedProfileRejectBeforeAnyCodeExecution() = runBlocking<Unit> {
        val stale = installer.review(offer)
        refresh()
        assertTrue(runCatching { installer.approve(stale) }.isFailure); assertEquals(0, loads)
        val moved = installer.review(offer)
        profile = "other"
        assertTrue(runCatching { installer.approve(moved) }.isFailure); assertEquals(0, loads)
        assertNull(packages.parent(packageKey))
    }

    @Test fun retainedCodeRediscoveryAndRollbackNeedNoDownloadAndKeepProfileLocalGrants() = runBlocking<Unit> {
        val first = installer.approve(installer.review(offer))
        val ids = packages.installedSources(profile).map { it.source.sourceId }
        val rediscovered = installer.rediscoverInstalled(installer.reviewInstalled(first))
        installer.commit(rediscovered)
        assertEquals(1, downloads)
        profile = "other"
        val other = installer.reviewInstalled(requireNotNull(packages.parent(packageKey)))
        val before = loads
        assertTrue(runCatching { installer.rediscoverInstalled(other) }.isFailure); assertEquals(before, loads)
        profile = "viewer"
        version = 8; refresh()
        val updated = installer.approve(installer.review(offer))
        assertEquals(ids, packages.installedSources(profile).map { it.source.sourceId })
        assertEquals(8, updated.currentCode!!.nativeVersion)
        val rolledBack = installer.approve(installer.reviewInstalled(updated, rollback = true))
        assertEquals(7, rolledBack.currentCode!!.nativeVersion); assertEquals(2, downloads)
        assertEquals(ids, packages.installedSources(profile).map { it.source.sourceId })
    }
}

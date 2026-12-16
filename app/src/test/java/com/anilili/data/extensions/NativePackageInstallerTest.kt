package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.model.MediaKind
import com.anilili.data.storage.MediaDatabase
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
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

/** Real staging/consent/JVM host/discovery/storage flow. Android ART and devices remain tester-owned. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class NativePackageInstallerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefix = "com.anilili.data.extensions.fixture.TrustedNativeFixturePlugin"
    private val repo = "https://repository.example/repo.json"
    private val list = "https://repository.example/plugins.json"
    private val packageKey get() = cloudStreamPackageKey(repo, "Fixture")
    private var profile = "viewer"
    private var loads = 0
    private var downloads = 0
    private lateinit var database: MediaDatabase
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var packages: NativePackageStore
    private lateinit var installer: NativePackageInstaller
    private lateinit var files: NativeExtensionFiles
    private lateinit var loader: CloudStreamPluginLoader
    private lateinit var repository: NativeRepositoryState
    private lateinit var offer: NativeRepositoryOfferState
    private lateinit var bytes: ByteArray
    private val calls = OkHttpClient.Builder().addInterceptor { chain ->
        downloads++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(bytes.toResponseBody()).build()
    }.build()
    @Before fun open() = runBlocking<Unit> {
        // Give this in-process Binder fixture the positive caller PID required by the real host.
        org.robolectric.shadows.ShadowProcess.setPid(202)
        context.deleteDatabase("native-installer.db")
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        database = MediaDatabase(context, "native-installer.db")
        registry = ExtensionRepositoryRegistry(database)
        preferences = NativeSourcePreferences(context) { profile }; packages = registry.nativePackages(preferences)
        repository = registry.addCloudStreamRepository(CloudStreamRepositoryFormat.manifest(repo,
            """{"name":"Fixture","pluginLists":["$list"]}""".toByteArray()), 0)
        refreshOffer()
        bytes = fixtureArchive(7)
        files = NativeExtensionFiles(context)
        loader = CloudStreamPluginLoader(files, context, classLoader = { file, parent ->
            loads++
            object : URLClassLoader(arrayOf(file.toURI().toURL()), parent) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (!name.startsWith(prefix)) return super.loadClass(name, resolve)
                    return (findLoadedClass(name) ?: findClass(name)).also { if (resolve) resolveClass(it) }
                }
            }
        })
        installer = NativePackageInstaller(registry, packages, SourcePackageInstaller(registry, true, 7, 22, "armeabi-v7a"),
            preferences, files, NativePackageClient(files, calls), loader) { profile }
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("sdk_write", true).commit() }
    }
    private fun fixtureArchive(version: Int): ByteArray =
        ByteArrayOutputStream().also { output -> JarOutputStream(output).use { jar ->
            for ((path, content) in nativeFixtureClasses(javaClass.classLoader!!, prefix)) {
                jar.putNextEntry(JarEntry(path)); jar.write(content); jar.closeEntry()
            }
            jar.putNextEntry(JarEntry("manifest.json")); jar.write("""{"pluginClassName":"$prefix","version":$version}""".toByteArray()); jar.closeEntry()
        } }.toByteArray()
    private suspend fun refreshOffer(version: Int = 7) {
        val entries = CloudStreamRepositoryFormat.plugins(repository.manifest, list,
            """[{"internalName":"Fixture","name":"Fixture","url":"https://download.example/fixture.cs3","version":$version}]""".toByteArray())
        registry.cacheCloudStreamOffers(registry.cloudStreamList(repository, list), entries)
        offer = registry.reviewCloudStreamOffer(repository, entries.single().offerKey)
    }
    @After fun close() {
        com.anilili.data.extensions.fixture.NativeFixtureCapture.videoGate = null
        com.anilili.data.extensions.fixture.NativeFixtureCapture.videoDrained = false
        preferences.pause(); database.close(); context.deleteDatabase("native-installer.db")
        val root = File(context.noBackupFilesDir, "native-extensions")
        root.listFiles()?.forEach { check(it.delete()) }; if (root.exists()) check(root.delete())
        calls.dispatcher.cancelAll(); calls.connectionPool.evictAll()
    }
    private fun sdkLogin() = preferences.open(profile, packageKey).use { it.getSharedPreferences("cs3_datastore", 0).getString("login", null) }
    private fun source(code: NativePackageCode, suffix: String) = NativeSourceDescription(packageKey, null,
        NativeCloudStreamSelector("$prefix\$$suffix", "Shared display name", "a".repeat(64)), code.nativeVersion,
        setOf(MediaKind.ANIME), listOf("en"), setOf("search"), "general")

    @Test fun repositoryAndByteReviewNeverExecuteAndDecliningDeletesItsStage() = runBlocking<Unit> {
        val review = installer.review(offer)
        assertEquals(0, loads); assertNull(packages.parent(packageKey)); assertNull(sdkLogin())
        assertEquals(extensionSha256(bytes), review.code.artifact.sha256)
        assertTrue(File(context.noBackupFilesDir, "native-extensions").listFiles()!!.single().name.endsWith(".part"))
        review.close()
        assertTrue(File(context.noBackupFilesDir, "native-extensions").listFiles()!!.isEmpty())
        assertTrue(runCatching { installer.approve(review) }.isFailure); assertEquals(0, loads)
    }

    @Test fun inactiveBrowserCleanupUsesHistoricalOwnersAndRefusesLiveOrUnknownSettingsProcesses() = runBlocking<Unit> {
        installer.approve(installer.review(offer))
        val domain = nativeSettingsBrowserDomain(profile, packageKey)
        val cookie = File(context.applicationInfo.dataDir, "app_webview_${nativeSettingsBrowserSuffix(domain)}/Default/Cookies").apply {
            check(parentFile!!.isDirectory || parentFile!!.mkdirs()); writeText("private fixture")
        }
        val loadsBeforeCleanup = loads
        val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fun broker(present: Boolean?) = NativeSettingsBroker(context, packages, preferences, files, registry.changes, cleanupScope,
            quiesce = { error("Cleanup must not open or pause another source") }, processPresent = { present })
        try {
            assertTrue(runCatching { broker(false).removeInactiveBrowserData("viewer") { profile } }.isFailure)
            profile = "other-viewer"
            for (present in listOf(true, null)) {
                assertTrue(runCatching { broker(present).removeInactiveBrowserData("viewer") { profile } }.isFailure)
                assertTrue(cookie.exists())
            }
            broker(false).removeInactiveBrowserData("viewer") { profile }
            assertFalse(cookie.exists()); assertEquals(loadsBeforeCleanup, loads)
            // No native history means no browser owner to touch or process to quiesce.
            broker(null).removeInactiveBrowserData("unused-profile") { profile }
        } finally { cleanupScope.cancel() }
    }

    @Test fun explicitApprovalDiscoversAllChildrenAndCommitsPrivateSdkSettingsTogether() = runBlocking<Unit> {
        val review = installer.review(offer); val code = review.code
        val parent = installer.approve(review)
        assertTrue(parent.active); assertEquals(1, loads); assertNotNull(sdkLogin())
        for (suffix in listOf("First", "Second")) {
            val installed = packages.load(profile, source(code, suffix).ownerKey)
            assertEquals("$prefix\$$suffix", installed.source.selector.className)
            assertEquals(parent.lifecycle, installed.parent.lifecycle)
        }
        assertTrue(runCatching { installer.approve(review) }.isFailure); assertEquals(1, loads)
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_pending_approvals", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun failedDiscoveryPreservesWorkingSettingsAndCanBeReviewedAgain() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("throw_load", true).commit() }
        assertTrue(runCatching { installer.approve(installer.review(offer)) }.isFailure)
        assertEquals(1, loads); assertNull(sdkLogin()); assertNull(packages.parent(packageKey))
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("throw_load", false).commit() }
        assertTrue(installer.approve(installer.review(offer)).active); assertNotNull(sdkLogin())
    }

    @Test fun repeatedClassIdentityDialogCanCorrectChoicesAndCommitWithoutRepeatingExecution() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("repeat_provider_class", true).commit() }
        val discovered = installer.discoverApproved(installer.review(offer))
        try {
            assertEquals(1, loads); assertNull(packages.parent(packageKey)); assertNull(sdkLogin())
            assertEquals(3, discovered.discovery.sources.size); assertEquals(2, discovered.discovery.requiredChoices.size)
            assertTrue(runCatching { installer.commit(discovered) }.isFailure)
            assertTrue(runCatching { installer.commit(discovered, discovered.discovery.requiredChoices.associateWith { "same" }) }.isFailure)
            assertEquals(1, loads); assertNull(packages.parent(packageKey)); assertNull(sdkLogin())
            val choices = discovered.discovery.sources.filter { it.selector.fingerprint in discovered.discovery.requiredChoices }
                .associate { it.selector.fingerprint to if (it.name == "Configured clone") "custom-slot" else "original-slot" }
            val expected = discovered.discovery.finish(choices)
            val parent = installer.commit(discovered, choices)
            assertTrue(parent.active); assertEquals(1, loads); assertNotNull(sdkLogin())
            expected.forEach { assertEquals(it.sourceId, packages.load(profile, it.ownerKey).source.sourceId) }
            assertTrue(runCatching { installer.commit(discovered, choices) }.isFailure)
        } finally { discovered.cancel(); discovered.cancel() }
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_pending_approvals", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun cancellingDiscoveryDiscardsStagedSdkWritesAndReleasesPendingArtifactReference() = runBlocking<Unit> {
        val discovered = installer.discoverApproved(installer.review(offer))
        assertEquals(1, loads); assertNull(sdkLogin()); assertNull(packages.parent(packageKey))
        assertEquals(0, packages.collectFiles(files))
        discovered.cancel(); discovered.cancel()
        assertTrue(runCatching { installer.commit(discovered) }.isFailure)
        assertNull(sdkLogin()); assertNull(packages.parent(packageKey)); assertEquals(1, loads)
        assertEquals(1, packages.collectFiles(files))
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_pending_approvals", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun changedOfferOrProfileAfterDiscoveryCannotCommitItsOldBinding() = runBlocking<Unit> {
        val oldOffer = installer.discoverApproved(installer.review(offer))
        refreshOffer()
        assertTrue(runCatching { installer.commit(oldOffer) }.isFailure)
        val oldProfile = installer.discoverApproved(installer.review(offer))
        profile = "other"
        try { assertTrue(runCatching { installer.commit(oldProfile) }.isFailure) }
        finally { profile = "viewer"; oldOffer.cancel(); oldProfile.cancel() }
        assertNull(sdkLogin()); assertNull(packages.parent(packageKey)); assertEquals(2, loads)
        database.registryTransaction { rawQuery("SELECT COUNT(*) FROM extension_native_pending_approvals", null).use { it.moveToFirst(); assertEquals(0, it.getInt(0)) } }
    }

    @Test fun discoverySnapshotRetainsIdentityChoicesAfterProvidersChangeAndRejectsIndistinguishableClones() {
        val code = NativePackageCode(repo, "Fixture", true, NativeExtensionArtifact(100, "a".repeat(64)), prefix, 7, false)
        fun clone(label: String) = object : MainAPI() { override var name = label; override var mainUrl = "https://$label.example" }
        val one = clone("one"); val two = clone("two")
        val draft = discoverCloudStreamSources(code, listOf(one, two), false)
        one.name = "changed"; one.mainUrl = "https://changed.example"
        val choices = draft.sources.associate { it.selector.fingerprint to it.name }
        val found = draft.finish(choices)
        assertEquals(setOf("one", "two"), found.map { it.name }.toSet())
        assertEquals(setOf("one", "two"), found.map { it.discriminator }.toSet())
        assertTrue(runCatching { discoverCloudStreamSources(code, listOf(two, two), false) }.isFailure)
        assertTrue(runCatching { draft.finish(choices + ("f".repeat(64) to "unused")) }.isFailure)
    }

    @Test fun installedSettingsRediscoveryUsesRetainedBytesAndProfileGrantWithoutDownloading() = runBlocking<Unit> {
        val parent = installer.approve(installer.review(offer))
        assertEquals(1, downloads); assertEquals(1, loads)
        val local = installer.reviewInstalled(parent)
        assertEquals(parent.currentCode!!.snapshotSha256, local.code.snapshotSha256)
        assertEquals(1, downloads); assertEquals(1, loads)
        val configured = installer.rediscoverInstalled(local)
        val updated = installer.commit(configured)
        assertEquals(parent.lifecycle, updated.lifecycle); assertEquals(1, downloads); assertEquals(2, loads)
        profile = "other"
        assertTrue(runCatching { installer.rediscoverInstalled(installer.reviewInstalled(updated)) }.isFailure)
        assertEquals(2, loads); assertEquals(1, downloads)
        val approved = installer.discoverApproved(installer.reviewInstalled(updated))
        installer.commit(approved)
        assertEquals(3, loads); assertEquals(1, downloads)
        assertTrue(packages.load(profile, source(updated.currentCode!!, "First").ownerKey).parent.active)
        profile = "viewer"
        assertNotNull(sdkLogin())
    }

    @Test fun retainedRollbackUsesItsOwnExactArchiveAndDoesNotDownloadOrExecuteTheNewVersion() = runBlocking<Unit> {
        val first = installer.approve(installer.review(offer))
        bytes = fixtureArchive(8); refreshOffer(8)
        val second = installer.approve(installer.review(offer))
        assertEquals(first.currentCode!!.snapshotSha256, second.previousSha256)
        assertEquals(2, downloads); assertEquals(2, loads)
        val rollback = installer.reviewInstalled(second, rollback = true)
        assertEquals(first.currentCode!!.artifact, rollback.code.artifact)
        assertEquals(2, downloads); assertEquals(2, loads)
        val restored = installer.commit(installer.discoverApproved(rollback))
        assertEquals(first.currentCode!!.snapshotSha256, restored.currentCode!!.snapshotSha256)
        assertEquals(second.currentCode!!.snapshotSha256, restored.previousSha256)
        assertEquals(2, downloads); assertEquals(3, loads)
        assertEquals(7L, packages.load(profile, source(restored.currentCode!!, "First").ownerKey).installation.versionCode)
    }

    @Test fun damagedInstalledBytesRequireSeparateReviewedRepairAndNormalUpdatesPreserveThem() = runBlocking<Unit> {
        val parent = installer.approve(installer.review(offer))
        val artifact = parent.currentCode!!.artifact
        val installed = File(context.noBackupFilesDir, "native-extensions/${artifact.sha256}.native")
        assertTrue(installed.setWritable(true)); installed.writeText("recovery fixture"); assertTrue(installed.setReadOnly())
        assertTrue(runCatching { installer.reviewInstalled(parent) }.isFailure)
        assertTrue(runCatching { installer.approve(installer.review(offer)) }.isFailure)
        assertEquals("recovery fixture", installed.readText()); assertEquals(1, loads)
        assertEquals(parent.lifecycle, packages.parent(packageKey)!!.lifecycle)
        val repaired = installer.commit(installer.repairAndDiscoverApproved(installer.review(offer)))
        assertEquals(parent.lifecycle, repaired.lifecycle); assertEquals(artifact, repaired.currentCode!!.artifact)
        assertEquals(2, loads); assertEquals(installed, files.verifiedFile(artifact))
    }

    @Test fun changedListOrProfileCannotExecutePreviouslyReviewedBytes() = runBlocking<Unit> {
        val stale = installer.review(offer); refreshOffer()
        assertTrue(runCatching { installer.approve(stale) }.isFailure); assertEquals(0, loads)
        val originalProfile = installer.review(offer); profile = "other"
        assertTrue(runCatching { installer.approve(originalProfile) }.isFailure); assertEquals(0, loads)
        profile = "viewer"; assertNull(sdkLogin()); assertNull(packages.parent(packageKey))
    }

    @Test fun animeFilmsStayAnimeAndRepeatedClassesNeedExplicitStableDiscrimination() {
        assertEquals(MediaKind.ANIME, cloudStreamKind(TvType.AnimeMovie))
        val code = NativePackageCode(repo, "Fixture", true, NativeExtensionArtifact(100, "a".repeat(64)), prefix, 7, false)
        val first = object : MainAPI() { override var name = "One"; override var mainUrl = "https://one.example" }
        // Same anonymous class via a factory, as configured bundles commonly register clones.
        fun clone(name: String) = object : MainAPI() { override var name = name; override var mainUrl = "https://$name.example" }
        val clones = listOf(clone("one"), clone("two"))
        assertTrue(runCatching { describeCloudStreamSources(code, clones, false, emptyMap()) }.isFailure)
        val choices = clones.associate { NativeCloudStreamSelector(it.javaClass.name, it.name,
            extensionSha256(it.mainUrl.toByteArray())).fingerprint to it.name }
        val found = describeCloudStreamSources(code, clones, false, choices)
        assertEquals(2, found.map { it.ownerKey }.distinct().size)
        assertEquals(setOf("one", "two"), found.map { it.discriminator }.toSet())
        assertEquals(1, describeCloudStreamSources(code, listOf(first), false, emptyMap()).size)
    }

    @Test fun approvedNativeSourceReachesSharedControllerCatalogueUnitsAnd1080pWithoutJsAndUninstallRevokesIt() = runBlocking<Unit> {
        val review = installer.review(offer); val code = review.code; val parent = installer.approve(review)
        val owner = source(code, "First").ownerKey
        val controller = SourceSessionController(registry, true, 7, 22, "armeabi-v7a",
            profileId = { profile }, isEnabled = { true }, settings = { error("Native used signed JS settings") },
            preferenceChanges = MutableStateFlow(0), playing = MutableStateFlow(false), bootstrap = { error("Native used JS bootstrap") },
            host = { error("Native used JS host") }, nativeRuntime = NativeSourceRuntime(packages, preferences, files, loader))
        var playback: SourceVideoTransport? = null
        try {
            val loadsBeforeInventory = loads
            val installed = controller.installedSources(profile).single { it.ownerKey == owner }
            assertEquals(listOf(packageKey), packages.historicalPackages(profile))
            assertTrue(packages.historicalPackages("other-viewer").isEmpty())
            assertEquals(loadsBeforeInventory, loads) // Inventory must not start native code.
            profile = "other-viewer"
            assertTrue(controller.installedSources(profile).isEmpty())
            assertTrue(runCatching { controller.installedSources("viewer") }.isFailure)
            profile = "viewer"
            val catalogue = SourceCatalogRepository(controller)
            val sections = catalogue.homeSections(owner, "fixture-route")
            assertEquals(listOf("Featured", "Featured"), sections.map { it.label })
            assertEquals(2, sections.map { it.id }.distinct().size)
            assertTrue(sections.all { EXTENSION_HASH.matches(it.id) })
            assertEquals("Section 1 page 1", catalogue.popular(owner, "fixture-route", 1, section = sections.first()).items.single().title)
            val nextCatalogue = catalogue.popular(owner, "fixture-route", 2, section = sections.last())
            assertEquals("Section 2 page 2", nextCatalogue.items.single().title); assertEquals(false, nextCatalogue.hasMore)
            assertTrue(runCatching { catalogue.popular(owner, "fixture-route", 1,
                section = SourceHomeSection("0".repeat(64), "Forged", sections.first().authority)) }.isFailure)
            profile = "other-viewer"
            assertTrue(runCatching { catalogue.popular(owner, "fixture-route", 1, section = sections.first()) }.isFailure)
            profile = "viewer"
            val item = catalogue.search(owner, "fixture-route", "catalogue-query", 1).items.single()
            assertEquals(MediaKind.ANIME, item.ref.kind); assertEquals("MOVIE", item.ref.format)
            val detail = catalogue.detail(owner, "fixture-route", item)
            assertEquals(item.ref.target, detail.item.ref.target)
            val unit = catalogue.units(owner, "fixture-route", detail.item).single()
            val video = catalogue.streams(owner, "fixture-route", unit)
            assertEquals("1080p", video.sources.single().quality); assertEquals(SourceVideoContainer.HLS, video.sources.single().container)
            assertEquals("native-subtitle-fixture", video.sources.single().subtitles.single().headers["Cookie"])
            assertEquals(SourceVideoAudio.UNKNOWN, video.sources.single().audio)
            controller.requireCurrent(video.authority)
            val authority = controller.resourceAuthority(installed, profile, requireNotNull(item.configurationSha256))
            assertEquals(video.authority.authoritySha256, authority.authoritySha256)
            assertTrue(runCatching { controller.resourceAuthority(installed, profile, "0".repeat(64)) }.isFailure)
            com.anilili.data.privacy.IncognitoMode.init(context)
            check(com.anilili.data.privacy.IncognitoMode.set(false))
            val library = com.anilili.data.library.SourceLibraryStore(context, database)
            val account = database.accountScope(profile)
            library.save(account, installed, item, "CURRENT")
            assertEquals(item.ref.target, library.page(account, hideAdult = false).entries.single().ref.target)
            val history = library.prepareHistory(account, installed, item, unit, false)!!
            val progress = com.anilili.data.storage.VideoProgressStore(database)
            progress.save(account, item.ref, unit.unitId, 2345, 9000, false, history = history)
            val saved = library.open(account, item.ref)!!
            assertEquals(owner, saved.ownerKey)
            assertEquals(unit.unitId, saved.unitId)
            assertEquals(item.locator, saved.item.locator)
            assertEquals(2345L, progress.get(account, saved.item.ref, saved.unitId!!)!!.positionMs)
            val streaming = controller.videoTransport(video, 0) {}.also { playback = it }
            streaming.requireCurrent()
            packages.uninstall(parent)
            assertEquals(listOf(packageKey), packages.historicalPackages(profile))
            assertTrue(controller.installedSources(profile).none { it.ownerKey == owner })
            assertNotNull(library.open(account, item.ref)) // Removing code keeps exact saved ownership/history.
            library.remove(account, item.ref)
            assertFalse(library.get(account, item.ref)!!.saved)
            assertEquals(unit.unitId, library.open(account, item.ref)!!.unitId)
            assertTrue(runCatching { streaming.requireCurrent() }.isFailure)
            assertTrue(runCatching { controller.requireCurrent(video.authority) }.isFailure)
            assertTrue(runCatching { catalogue.search(owner, "fixture-route", "catalogue-query", 1) }.isFailure)
            assertTrue(runCatching { catalogue.popular(owner, "fixture-route", 1, section = sections.first()) }.isFailure)
        } finally { playback?.close(); controller.close() }
    }

    @Test fun approvedNativeObservationEmitsBeforeResolutionEndsAndUninstallDrainsItsOriginalScope() = runBlocking<Unit> {
        val review = installer.review(offer)
        val owner = source(review.code, "First").ownerKey
        val parent = installer.approve(review)
        val controller = SourceSessionController(registry, true, 7, 22, "armeabi-v7a",
            profileId = { profile }, isEnabled = { true }, settings = { error("Native used JS settings") },
            preferenceChanges = MutableStateFlow(0), playing = MutableStateFlow(false), bootstrap = { error("Native used JS bootstrap") },
            host = { error("Native used JS host") }, nativeRuntime = NativeSourceRuntime(packages, preferences, files, loader))
        val capture = com.anilili.data.extensions.fixture.NativeFixtureCapture
        try {
            val catalogue = SourceCatalogRepository(controller)
            val item = catalogue.search(owner, "progressive", "catalogue-query", 1).items.single()
            val unit = catalogue.units(owner, "progressive", item).single()
            val first = CompletableDeferred<SourceVideoResult>()
            val gate = CompletableDeferred<Unit>().also { capture.videoGate = it }
            val snapshots = mutableListOf<SourceVideoResult>()
            val work = async { catalogue.observeStreams(owner, "progressive", unit) { snapshots += it; first.complete(it) } }
            val initial = withTimeout(5000) { first.await() }
            assertEquals("720p", initial.sources.single().quality)
            assertFalse(work.isCompleted); controller.requireCurrent(initial.authority)
            gate.complete(Unit); withTimeout(5000) { work.await() }
            assertEquals(listOf("720p", "1080p"), snapshots.last().sources.map { it.quality })
            assertEquals("native-subtitle-fixture", snapshots.last().sources[0].subtitles.single().headers["Cookie"])
            assertTrue(capture.videoDrained)
            capture.videoDrained = false
            capture.videoGate = CompletableDeferred()
            val again = CompletableDeferred<Unit>()
            val cancelled = async { runCatching { catalogue.observeStreams(owner, "progressive", unit) { again.complete(Unit) } } }
            withTimeout(5000) { again.await() }
            packages.uninstall(parent)
            assertTrue(withTimeout(5000) { cancelled.await() }.isFailure)
            assertTrue(capture.videoDrained)
            assertTrue(runCatching { controller.requireCurrent(initial.authority) }.isFailure)
        } finally { controller.close(); capture.videoGate = null }
    }

    @Test fun durableRuntimeReferenceRetainsCodeAfterUninstallWithoutRestoringExecutionGrant() = runBlocking<Unit> {
        val review = installer.review(offer); val code = review.code
        val parent = installer.approve(review)
        val owner = source(code, "First").ownerKey
        val installed = packages.load(profile, owner)
        val handle = packages.pinRuntime(installed, files, "fixture:settings", "armeabi-v7a", java.util.UUID.randomUUID().toString())
        val lease = handle.lease
        assertEquals(lease.fingerprint, packages.runtimeLeases().single().fingerprint)
        val file = files.verifiedFile(code.artifact)
        // Model main-process pin loss while its previously durable public reference survives.
        handle.closeAndJoin()
        database.registryTransaction(write = true) { insertNativeRuntimeLease(lease) }
        packages.uninstall(parent)
        assertTrue(runCatching { packages.load(profile, owner) }.isFailure)
        assertEquals(0, packages.collectFiles(files)); assertTrue(file.exists())
        assertTrue(runCatching { packages.requireRuntimeIdle(code.artifact) }.isFailure)
        files.stage(code.artifact) { bytes.inputStream() }.use { staged ->
            assertTrue(runCatching { files.repair(staged) { runBlocking { packages.requireRuntimeIdle(code.artifact) } } }.isFailure)
            assertEquals(code.artifact.sha256, extensionSha256(file.readBytes()))
        }
        database.registryTransaction(write = true) { assertTrue(releaseNativeRuntimeLease(lease)) }
        assertEquals(1, packages.collectFiles(files)); assertFalse(file.exists())
    }

    @Test fun failedRuntimeReservationReleasesVerifiedPinAndCreatesNoGrantOrLease() = runBlocking<Unit> {
        val review = installer.review(offer); val code = review.code
        val parent = installer.approve(review)
        val installed = packages.load(profile, source(code, "First").ownerKey)
        val file = files.verifiedFile(code.artifact)
        database.registryTransaction { execSQL("CREATE TRIGGER fail_runtime_lease BEFORE INSERT ON extension_native_runtime_leases BEGIN SELECT RAISE(ABORT,'fixture runtime reservation'); END") }
        assertTrue(runCatching { packages.pinRuntime(installed, files, "fixture:settings", "armeabi-v7a", java.util.UUID.randomUUID().toString()) }.isFailure)
        assertTrue(packages.runtimeLeases().isEmpty())
        packages.uninstall(parent)
        assertEquals(1, packages.collectFiles(files)); assertFalse(file.exists())
    }

    @Test fun settingsBrokerRevokesUninstalledCodeButRetainsItBeyondDrainUntilProcessAbsence() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("settings_ui", true).commit() }
        val review = installer.review(offer); val code = review.code
        val parent = installer.approve(review)
        val owner = source(code, "First").ownerKey
        val present = java.util.concurrent.atomic.AtomicReference<Boolean?>(false)
        val released = java.util.concurrent.atomic.AtomicInteger()
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = NativeSettingsBroker(context, packages, preferences, files, registry.changes, lifetime,
            quiesce = { NativeSettingsAdmission { released.incrementAndGet(); Unit } }, processPresent = { present.get() })
        var client: NativeSettingsBinderClient? = null
        var remote: NativeSettingsPrivateContext? = null
        try {
            val visit = broker.open(profile, owner)
            val revoked = CompletableDeferred<Unit>()
            val connection = NativeSettingsBinderClient(requireNotNull(visit.intent.extras?.getBinder(NativeSettingsActivity.EXTRA_CAPABILITY)), {
                remote?.retire(); revoked.complete(Unit)
            }).also { client = it }
            val launch = NativeSettingsLaunch.decode(connection.descriptor())
            assertEquals(code.snapshotSha256, launch.code.snapshotSha256)
            assertEquals(owner, launch.source.ownerKey)
            assertEquals(nativeSettingsBrowserDomain(profile, packageKey), launch.browserDomain)
            assertNotEquals(launch.browserDomain, nativeSettingsBrowserDomain("another-viewer", packageKey))
            assertNotEquals(launch.browserDomain, nativeSettingsBrowserDomain(profile, "f".repeat(64)))
            assertTrue(runCatching { NativeSettingsLaunch.decode(kotlinx.serialization.json.JsonObject(launch.encode() + ("token" to kotlinx.serialization.json.JsonPrimitive("forbidden")))) }.isFailure)
            val privateView = NativeSettingsPrivateContext(context, connection).also { remote = it }
            val prefs = privateView.getSharedPreferences("cs3_datastore", 0)
            assertTrue(prefs.edit().putString("login", "private-ui-fixture").commit())
            assertEquals("private-ui-fixture", sdkLogin())
            assertFalse(extensionCanonical(launch.encode()).toString(Charsets.UTF_8).contains("private-ui-fixture"))
            present.set(true)
            packages.uninstall(parent)
            withTimeout(5000) { revoked.await() }
            assertTrue(runCatching { prefs.all }.isFailure)
            connection.close() // SDK drain acknowledgement alone does not retire file ownership.
            assertNull(withTimeoutOrNull(300) { visit.awaitClosed() })
            assertEquals(1, packages.runtimeLeases().size); assertEquals(0, released.get())
            assertEquals(0, packages.collectFiles(files))
            present.set(false)
            withTimeout(5000) { visit.awaitClosed() }
            assertTrue(packages.runtimeLeases().isEmpty()); assertEquals(1, released.get())
            assertEquals(1, packages.collectFiles(files))
        } finally {
            present.set(false); remote?.retire(); client?.close(); lifetime.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test fun settingsPrelaunchFailureAndUnknownOldProcessCannotDropRetainedCode() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("settings_ui", true).commit() }
        val review = installer.review(offer); val code = review.code
        installer.approve(review)
        val owner = source(code, "First").ownerKey
        val installed = packages.load(profile, owner)
        val retained = packages.pinRuntime(installed, files, settingsRuntimeHost(), settingsRuntimeAbi(), java.util.UUID.randomUUID().toString())
        val lease = retained.lease
        retained.closeAndJoin()
        database.registryTransaction(write = true) { insertNativeRuntimeLease(lease) }
        val present = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val released = java.util.concurrent.atomic.AtomicInteger()
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = NativeSettingsBroker(context, packages, preferences, files, registry.changes, lifetime,
            quiesce = { NativeSettingsAdmission { released.incrementAndGet(); Unit } }, processPresent = { present.get() })
        try {
            assertTrue(runCatching { broker.recoverDeadReferences() }.isFailure)
            assertEquals(1, packages.runtimeLeases().size)
            present.set(true)
            assertTrue(runCatching { broker.recoverDeadReferences() }.isFailure)
            present.set(false)
            assertEquals(1, broker.recoverDeadReferences())
            assertEquals(installed.authoritySha256, packages.load(profile, owner).authoritySha256)
            val visit = broker.open(profile, owner)
            visit.close() // startActivity failed or user left before the one-client attach.
            withTimeout(5000) { visit.awaitClosed() }
            assertTrue(packages.runtimeLeases().isEmpty()); assertEquals(1, released.get())
            assertEquals(installed.authoritySha256, packages.load(profile, owner).authoritySha256)
        } finally { lifetime.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun unresponsiveSettingsGetBoundedTerminationButCodeStillWaitsForConfirmedProcessExit() = runBlocking<Unit> {
        preferences.open(profile, packageKey).use { it.getSharedPreferences("native_fixture", 0).edit().putBoolean("settings_ui", true).commit() }
        val review = installer.review(offer); val code = review.code; installer.approve(review)
        val present = java.util.concurrent.atomic.AtomicReference<Boolean?>(false)
        val terminated = CompletableDeferred<Unit>()
        val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var connection: NativeSettingsBinderClient? = null
        val broker = NativeSettingsBroker(context, packages, preferences, files, registry.changes, lifetime,
            quiesce = { NativeSettingsAdmission {} }, processPresent = { present.get() }, terminate = {
                // Model the Binder retirement delivered by process death; this is not an OS kill test.
                connection?.close(); terminated.complete(Unit)
            }, graceMillis = 20)
        try {
            val visit = broker.open(profile, source(code, "First").ownerKey)
            connection = NativeSettingsBinderClient(requireNotNull(visit.intent.extras?.getBinder(NativeSettingsActivity.EXTRA_CAPABILITY)), onRetired = {})
            present.set(true)
            assertFalse(terminated.isCompleted)
            visit.close()
            withTimeout(5000) { terminated.await() }
            assertEquals(1, packages.runtimeLeases().size)
            assertNull(withTimeoutOrNull(100) { visit.awaitClosed() })
            present.set(false)
            withTimeout(5000) { visit.awaitClosed() }
            assertTrue(packages.runtimeLeases().isEmpty())
        } finally { present.set(false); connection?.close(); lifetime.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun installFlowSeparatesByteReviewCodeConsentAndFinalPublicationAndIgnoresOldDismissals() = runBlocking<Unit> {
        val flow = NativeSourceInstallFlow(installer) { profile }
        flow.reviewOffer(offer)
        val first = flow.state.value
        assertNotNull(first.review); assertEquals(0, loads); assertNull(packages.parent(packageKey))
        flow.cancel(first.ticket)
        assertNull(flow.state.value.review)
        assertTrue(File(context.noBackupFilesDir, "native-extensions").listFiles()!!.isEmpty())
        flow.reviewOffer(offer)
        val next = flow.state.value
        assertTrue(next.ticket > first.ticket)
        flow.cancel(first.ticket)
        assertSame(next.review, flow.state.value.review)
        flow.discover(next.ticket)
        assertEquals(1, loads); assertNull(packages.parent(packageKey))
        val discovery = requireNotNull(flow.state.value.discovery)
        assertEquals(2, discovery.discovery.sources.size)
        flow.commit(next.ticket, mapOf("unreviewed-selector" to "identity"))
        assertSame(discovery, flow.state.value.discovery); assertNotNull(flow.state.value.message)
        assertFalse(flow.state.value.working); assertNull(packages.parent(packageKey))
        flow.commit(next.ticket, emptyMap())
        assertNull(flow.state.value.discovery); assertTrue(packages.parent(packageKey)!!.active)
        assertEquals(2, packages.installedSources(profile).size)
        assertNotNull(sdkLogin())
        val originalOwners = packages.installedSources(profile).map { it.source.ownerKey }.toSet()
        val beforeDownloads = downloads
        flow.reviewInstalled(requireNotNull(packages.parent(packageKey)), reuseApproval = true)
        assertTrue(flow.state.value.reuseApproval)
        flow.discover(flow.state.value.ticket, existingGrant = true)
        flow.commit(flow.state.value.ticket, emptyMap())
        assertEquals(beforeDownloads, downloads)
        assertEquals(originalOwners, packages.installedSources(profile).map { it.source.ownerKey }.toSet())
    }

    @Test fun installFlowCannotSubstituteRediscoveryForInitialCodeApproval() = runBlocking<Unit> {
        val flow = NativeSourceInstallFlow(installer) { profile }
        flow.reviewOffer(offer)
        val ticket = flow.state.value.ticket
        flow.discover(ticket, existingGrant = true)
        assertEquals(0, loads); assertNull(packages.parent(packageKey))
        assertNull(flow.state.value.review); assertNull(flow.state.value.discovery)
        assertNotNull(flow.state.value.message); assertFalse(flow.state.value.working)
    }

    @Test fun cancellingInstallFlowWaitsForOwnedDiscoveryAndRetiresTheOriginalReview() = runBlocking<Unit> {
        val flow = NativeSourceInstallFlow(installer) { profile }
        flow.reviewOffer(offer)
        val ticket = flow.state.value.ticket
        val capture = com.anilili.data.extensions.fixture.NativeFixtureCapture
        val entered = java.util.concurrent.CountDownLatch(1); val gate = java.util.concurrent.CountDownLatch(1)
        capture.loadEntered = entered; capture.loadGate = gate
        val discovery = async(Dispatchers.Default) { flow.discover(ticket) }
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val cancelled = async(Dispatchers.Default) { flow.cancel(ticket) }
            assertNull(withTimeoutOrNull(100) { cancelled.await() })
            assertTrue(flow.state.value.working)
            gate.countDown()
            withTimeout(5000) { cancelled.await(); discovery.join() }
            assertTrue(discovery.isCancelled)
            assertNull(flow.state.value.review); assertNull(flow.state.value.discovery); assertFalse(flow.state.value.working)
            assertNull(packages.parent(packageKey)); assertNull(sdkLogin())
            assertEquals(1, packages.collectFiles(files))
        } finally {
            gate.countDown(); capture.loadGate = null; capture.loadEntered = null
            discovery.cancelAndJoin(); flow.cancel(ticket)
        }
    }

    @Test fun installFlowCannotPublishThePreviousProfilesPendingReview() = runBlocking<Unit> {
        val flow = NativeSourceInstallFlow(installer) { profile }
        flow.reviewOffer(offer)
        val ticket = flow.state.value.ticket
        profile = "other"
        flow.discover(ticket)
        assertEquals(0, loads); assertNull(packages.parent(packageKey))
        assertNull(flow.state.value.review); assertNull(flow.state.value.discovery)
        assertFalse(flow.state.value.working); assertNotNull(flow.state.value.message)
        assertTrue(packages.installedSources(profile).isEmpty())
        profile = "viewer"
        assertTrue(packages.installedSources(profile).isEmpty())
    }
}

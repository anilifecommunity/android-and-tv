package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.settings.CompiledSourceChoices
import com.anilili.data.storage.MediaDatabase
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.model.MangaPage
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaListFilterCapabilities
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBitmapFactory

/** Real controller/registry/private owners with an inert SDK provider, never live site execution. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class CompiledSourceRuntimeTest {
    private var profile = "viewer"
    private val decisions = MutableStateFlow(CompiledSourceChoices())
    private val disabled = mutableSetOf<String>()
    private val constructed = AtomicInteger()
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var database: MediaDatabase
    private lateinit var runtime: CompiledSourceRuntime
    private lateinit var controller: SourceSessionController
    private lateinit var inventory: KotatsuBundledInventory
    private var configure: (KotatsuCatalogTest.Api) -> Unit = {}
    private val contexts = mutableListOf<KotatsuLoaderContext>()
    @Before fun open() = runBlocking<Unit> {
        ShadowBitmapFactory.setAllowInvalidImageData(false)
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SecureTokenStore.PREFS_NAME, 0).edit().clear().commit()
        check(context.getDatabasePath("compiled-runtime.db").parentFile!!.let { it.isDirectory || it.mkdirs() })
        database = MediaDatabase(context, "compiled-runtime.db")
        preferences = NativeSourcePreferences(context) { profile }
        inventory = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        runtime = CompiledSourceRuntime(preferences, { inventory }, { expected -> check(expected == profile); decisions.value }, { profile }, true,
            userAgent = { "Fixture UA" }, parserFactory = { context, source ->
                contexts += context
                constructed.incrementAndGet(); KotatsuCatalogTest.Api(source).also(configure)
            })
        controller = SourceSessionController(ExtensionRepositoryRegistry(database), true, 8, 35, "arm64-v8a", { profile },
            { it !in disabled }, { error("Signed settings must not be used for compiled sources") }, decisions,
            MutableStateFlow(false), { error("Signed bootstrap must not run") }, compiledRuntime = runtime)
    }
    @After fun close() = runBlocking<Unit> { controller.close(); preferences.pause(); database.close() }
    private fun metadata() = inventory.sources.first { !it.broken && it.locale == "en" && it.contentType == "MANGA" }

    @Test fun inventoryIsInertAndActualCatalogueUsesTheThirdControllerArm() = runBlocking<Unit> {
        val sources = controller.installedSources(profile)
        assertEquals(983, sources.size)
        assertEquals(0, constructed.get())
        val available = runtime.inventory(profile)
        assertEquals(1376, available.size)
        assertEquals(393, available.count { it.source.metadata.broken && it.installation == null })
        assertEquals(0, constructed.get())
        val owner = metadata().ownerKey
        val catalogue = SourceCatalogRepository(controller)
        val first = catalogue.search(owner, "compiled-test", "query", 1, expectedProfile = profile)
        assertEquals("kotatsu", first.items.single().ref.sourceRef!!.engine)
        assertEquals(profile, first.items.single().profileId)
        val next = catalogue.search(owner, "compiled-test", "query", 2, continuation = first.continuation, expectedProfile = profile)
        assertEquals(2, requireNotNull(next.continuation).rawOffset)
        val detail = catalogue.detail(owner, "compiled-test", first.items.single())
        assertEquals(first.items.single().ref.target, detail.item.ref.target)
        assertEquals(3, constructed.get())
        val broken = inventory.sources.first { it.broken }
        assertTrue(runCatching { runtime.load(profile, broken.ownerKey) }.isFailure)
        assertEquals(3, constructed.get())
    }

    @Test fun selectedSharedLinksKeepActualCatalogueIdentityAndExistingControllerAuthority() = runBlocking<Unit> {
        val url = "https://books.example/title/original"
        configure = { api -> api.rows = listOf(api.manga(9007199254740993L).copy(publicUrl = url)) }
        val owner = metadata().ownerKey
        val catalogue = SourceCatalogRepository(controller)
        val item = requireNotNull(catalogue.selectedLink(owner, "selected-link", url, profile))
        assertEquals(9007199254740993L, KotatsuModelCodec.title(
            KotatsuCompiledCatalog.load().source(metadata().originalName), item.locator).id)
        assertEquals("kotatsu", item.ref.sourceRef!!.engine); assertEquals(profile, item.profileId)
        val detail = catalogue.detail(owner, "selected-link", item)
        assertEquals(item.ref.target, detail.item.ref.target)
        val unit = detail.units!!.single()
        assertNotNull(item.authority); assertNotNull(unit.authority)
        disabled += owner
        assertTrue(runCatching { catalogue.selectedLink(owner, "selected-link", url, profile) }.isFailure)
        disabled.clear(); decisions.value = decisions.value.change(owner, false, 1)
        assertTrue(runCatching { catalogue.selectedLink(owner, "selected-link", url, profile) }.isFailure)
        decisions.value = decisions.value.change(owner, true, 2)
        val before = constructed.get()
        assertTrue(runCatching { catalogue.detail(owner, "selected-link", item) }.isFailure)
        assertTrue(runCatching { catalogue.units(owner, "selected-link", item) }.isFailure)
        assertTrue(runCatching { catalogue.pages(owner, "selected-link", unit) }.isFailure)
        assertEquals(before, constructed.get()) // old locators reject before any new SDK parser starts
        val fresh = requireNotNull(catalogue.selectedLink(owner, "selected-link", url, profile))
        assertEquals(item.ref.target, fresh.ref.target)
        assertEquals(unit.unitId, catalogue.detail(owner, "selected-link", fresh).units!!.single().unitId)
        val expected = profile; profile = "other-profile"
        assertTrue(runCatching { catalogue.selectedLink(owner, "selected-link", url, expected) }.isFailure)
    }

    @OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
    @Test fun browserAdmissionRestoresSelectionIntoFreshMetadataAndRejectsChangedMeaning() = runBlocking<Unit> {
        var label = "Action"; var firstTag: MangaTag? = null; var seenTag: MangaTag? = null
        configure = { api ->
            api.filterCapabilities = MangaListFilterCapabilities(isSearchSupported = true, isSearchWithFiltersSupported = true,
                isMultipleTagsSupported = true)
            val tag = MangaTag(label, "action", api.source)
            if (firstTag == null) firstTag = tag
            api.options = MangaListFilterOptions(availableTags = setOf(tag))
            api.getListOverride = { _, _, filter -> seenTag = filter.tags?.single(); api.rows }
        }
        val catalogue = SourceCatalogRepository(controller); val owner = metadata().ownerKey
        val old = catalogue.filters(owner, "retry-filters", profile)
        val values = buildJsonObject { put("tags", buildJsonArray { add("action") }) }
        val selection = old.select(values, "query")
        val retained = SourceFilterRetry.capture(selection)
        val admission = controller.freezeForSettings(); admission.release()
        assertTrue(runCatching { old.validate() }.isFailure)
        val fresh = catalogue.filters(owner, "retry-filters", profile)
        var changed: SourceCatalogFilters? = null
        try {
            val restored = retained.restore(fresh, "query")
            assertSame(fresh, restored.snapshot); assertEquals(values, restored.values)
            catalogue.search(owner, "retry-filters", "query", 1, expectedProfile = profile, filters = restored)
            assertEquals("action", seenTag!!.key); assertNotSame(firstTag, seenTag)
            label = "Different meaning"
            changed = catalogue.filters(owner, "retry-filters", profile)
            assertTrue(runCatching { retained.restore(requireNotNull(changed), "query") }.exceptionOrNull() is SourceFilterRetryChanged)
            assertEquals(values, selection.values) // immutable old choices are not silently reset
            profile = "other-profile"
            assertTrue(runCatching { retained.restore(fresh, "query") }.isFailure)
        } finally { changed?.closeAndJoin(); fresh.closeAndJoin() }
    }

    @Test fun disabledRemovedAndConfigurationChangedSourcesCannotReuseOldAuthority() = runBlocking<Unit> {
        val owner = metadata().ownerKey
        val catalogue = SourceCatalogRepository(controller)
        val first = catalogue.search(owner, "scope-test", "query", 1)
        disabled += owner
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", first.items.single()) }.isFailure)
        assertEquals(1, constructed.get()); disabled.clear()
        decisions.value = decisions.value.change(owner, false, 1)
        assertTrue(controller.installedSources(profile).none { it.ownerKey == owner })
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", first.items.single()) }.isFailure)
        decisions.value = decisions.value.change(owner, true, 2)
        assertTrue(runCatching { catalogue.search(owner, "scope-test", "query", 2, continuation = first.continuation) }.isFailure)
        val restored = catalogue.search(owner, "scope-test", "query", 1)
        preferences.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use {
            assertTrue(it.getSharedPreferences(KotatsuSourceConfig.namespace(metadata().originalName), 0).edit().putString("domain", "changed.example").commit())
        }
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", restored.items.single()) }.isFailure)
        assertEquals(2, constructed.get())
        profile = "other-profile"
        assertTrue(runCatching { catalogue.detail(owner, "scope-test", restored.items.single()) }.isFailure)
        assertEquals(2, constructed.get())
    }

    @Test fun staleNonCancellableSuccessCannotPublishAfterTheProfileMoved() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        configure = { api -> api.getListOverride = { _, _, _ ->
            entered.complete(Unit); withContext(NonCancellable) { release.await(); api.rows }
        } }
        val owner = metadata().ownerKey
        val call = async { runCatching { SourceCatalogRepository(controller).search(owner, "late-result", "query", 1) } }
        withTimeout(15_000) { entered.await() }
        profile = "other-profile"
        release.complete(Unit)
        assertTrue(withTimeout(5000) { call.await() }.isFailure)
    }

    @Test fun actualPagesRetainOriginalExecutionAndUseLateGuardedImageCopy() = runBlocking<Unit> {
        val resolved = AtomicInteger(); val requests = AtomicInteger()
        configure = { api ->
            api.headers = Headers.Builder().add("X-Source-Fixture", "original").build()
            api.pagesOverride = { chapter ->
                assertEquals(Long.MIN_VALUE, chapter.id)
                listOf(MangaPage(Long.MIN_VALUE, "opaque:first", null, api.source),
                    MangaPage(9007199254740993L, "opaque:second", null, api.source))
            }
            api.pageUrlOverride = { page -> resolved.incrementAndGet(); "https://images.example/${page.id}?transient=one" }
            api.interceptorOverride = { chain ->
                assertEquals("original", chain.request().header("X-Source-Fixture"))
                requests.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(png().toResponseBody()).build()
            }
        }
        val pages = readerPages()
        try {
            assertEquals(0, resolved.get()); assertEquals(0, requests.get())
            assertTrue(pages[0].url.endsWith(":${Long.MIN_VALUE}:${Long.MIN_VALUE}"))
            assertTrue(pages[1].url.endsWith(":${Long.MIN_VALUE}:9007199254740993"))
            assertTrue(pages.all { it.native?.chapter is KotatsuImageChapter && it.headers.size == 0 })
            val context = contexts.last()
            context.requireCurrent() // catalogue session has closed; this exact parser remains leased
            val images = SourceImageRepository(RuntimeEnvironment.getApplication(), true, controller::requireCurrent,
                broker = { error("Account/general HTTP must not copy compiled pages") })
            images.load(pages[0]).use { assertTrue(it.width > 0 && it.height > 0); assertTrue(it.file.readBytes().contentEquals(png())) }
            assertEquals(1, resolved.get()); assertEquals(1, requests.get())
            images.load(pages[0]).close()
            assertEquals(1, resolved.get()) // same generation cache is private and verified
            images.load(pages[1]).close()
            assertEquals(2, resolved.get()); assertEquals(2, requests.get())
            closeSourcePageResourcesAndJoin(pages)
            assertTrue(runCatching { context.requireCurrent() }.isFailure)
            assertTrue(runCatching { images.load(pages[0]) }.isFailure)
        } finally { closeSourcePageResourcesAndJoin(pages) }
    }

    @Test fun onlyVisibleLatePageActionsRetainTypedVerificationAfterStagingCleanup() = runBlocking<Unit> {
        var verified = false
        configure = { api ->
            api.pagesOverride = { listOf(MangaPage(17, "opaque:verification-page", null, api.source)) }
            api.pageUrlOverride = {
                if (!verified) contexts.last().requestBrowserAction(api, "https://books.example/verify?token=private-fixture")
                "https://images.example/verified-page"
            }
            api.interceptorOverride = { chain -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(png().toResponseBody()).build() }
        }
        val pages = readerPages()
        val images = SourceImageRepository(RuntimeEnvironment.getApplication(), true, controller::requireCurrent,
            broker = { error("Compiled pages cannot use account/general HTTP") })
        val staging = File(RuntimeEnvironment.getApplication().cacheDir, "source-page-staging")
        try {
            // These repeated failures also prove that partial files and bounded permits are released.
            repeat(4) {
                val quiet = runCatching { images.load(pages.single()) }.exceptionOrNull()
                assertTrue(quiet is java.io.IOException); assertFalse(quiet is SourceBrowserActionRequired)
                assertTrue(staging.listFiles().orEmpty().isEmpty())
            }
            val failure = runCatching { images.load(pages.single(), allowBrowser = true) }.exceptionOrNull()
            assertTrue(failure is SourceBrowserActionRequired)
            val request = (failure as SourceBrowserActionRequired).request
            assertEquals(SourceMethod.PAGES, request.method)
            assertSame(pages.single().authority, request.authority)
            assertEquals(metadata().ownerKey, controller.compiledBrowserTarget(request).source.ownerKey)
            assertTrue(staging.listFiles().orEmpty().isEmpty())
            assertFalse(failure.toString().contains("private-fixture"))
            // Concrete source authority is still valid; a completed browser retry uses fresh pages.
            val admission = controller.freezeForSettings(); admission.release()
            assertTrue(runCatching { pages.single().native!!.chapter.validate() }.isFailure)
            verified = true
            val fresh = readerPages()
            try { images.load(fresh.single(), allowBrowser = true).use { assertArrayEquals(png(), it.file.readBytes()) } }
            finally { closeSourcePageResourcesAndJoin(fresh) }
        } finally { closeSourcePageResourcesAndJoin(pages) }
    }

    @Test fun pageIdentityBoundsAndForeignSourcesRejectBeforeAnyImageResolution() = runBlocking<Unit> {
        val resolved = AtomicInteger()
        configure = { api ->
            api.pagesOverride = { listOf(MangaPage(1, "opaque:first", null, api.source), MangaPage(1, "opaque:duplicate", null, api.source)) }
            api.pageUrlOverride = { resolved.incrementAndGet(); error("Invalid pages must not resolve") }
        }
        assertTrue(runCatching { readerPages() }.isFailure)
        configure = { api -> api.pagesOverride = { emptyList() } }
        assertTrue(runCatching { readerPages() }.isFailure)
        configure = { api -> api.pagesOverride = { List(2001) { MangaPage(it.toLong(), "opaque:$it", null, api.source) } } }
        assertTrue(runCatching { readerPages() }.isFailure)
        configure = { api -> api.pagesOverride = {
            val compiled = KotatsuCompiledCatalog.load()
            val foreign = compiled.source(compiled.sources.first { it.originalName != api.source.name }.originalName)
            listOf(MangaPage(1, "opaque:foreign", null, foreign))
        } }
        assertTrue(runCatching { readerPages() }.isFailure)
        assertEquals(0, resolved.get())
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
    }

    @Test fun removedDisabledChangedConfigurationAndProfileCannotReadRetainedPages() = runBlocking<Unit> {
        configure = { api -> api.pagesOverride = { listOf(MangaPage(1, "opaque:page", null, api.source)) } }
        val owner = metadata().ownerKey
        val disabledPages = readerPages()
        disabled += owner
        assertTrue(runCatching { disabledPages.single().native!!.chapter.validate() }.isFailure)
        closeSourcePageResourcesAndJoin(disabledPages); disabled.clear()
        val removed = readerPages()
        decisions.value = decisions.value.change(owner, false, 1)
        assertTrue(runCatching { removed.single().native!!.chapter.validate() }.isFailure)
        closeSourcePageResourcesAndJoin(removed)
        decisions.value = decisions.value.change(owner, true, 2)
        val changed = readerPages()
        preferences.open(profile, owner, NativePreferencePurpose.USER_SETTINGS).use {
            assertTrue(it.getSharedPreferences(KotatsuSourceConfig.namespace(metadata().originalName), 0).edit().putString("domain", "changed.example").commit())
        }
        assertTrue(runCatching { changed.single().native!!.chapter.validate() }.isFailure)
        closeSourcePageResourcesAndJoin(changed)
        val switched = readerPages()
        controller.pauseForProfileSwitch { preferences.pause() }
        profile = "other-profile"
        assertTrue(runCatching { switched.single().native!!.chapter.validate() }.isFailure)
        closeSourcePageResourcesAndJoin(switched)
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
    }

    @Test fun profileBarrierJoinsAnActualRetainedLateImageOperationBeforeReturning() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        configure = { api ->
            api.pagesOverride = { listOf(MangaPage(1, "opaque:page", null, api.source)) }
            api.pageUrlOverride = {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                "https://images.example/late"
            }
            api.interceptorOverride = { requests.incrementAndGet(); error("Retired page must not make a request") }
        }
        val pages = readerPages()
        val images = SourceImageRepository(RuntimeEnvironment.getApplication(), true, controller::requireCurrent)
        val read = async { runCatching { images.load(pages.single()) } }
        withTimeout(15_000) { entered.await() }
        val barrier = async { controller.pauseForProfileSwitch { preferences.pause() } }
        try {
            withTimeout(5000) { while (runCatching { contexts.last().requireCurrent() }.isSuccess) yield() }
            assertFalse(barrier.isCompleted) // the SDK callback is still alive, even though its context is revoked
        } finally { release.complete(Unit) }
        assertTrue(withTimeout(5000) { read.await() }.isFailure)
        withTimeout(5000) { barrier.await() }
        closeSourcePageResourcesAndJoin(pages)
        assertEquals(0, requests.get())
        val staging = File(RuntimeEnvironment.getApplication().cacheDir, "source-page-staging")
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun managedArtworkUsesActualParserAndPrivateStagingThenJoinsItsTemporaryExecution() = runBlocking<Unit> {
        val requests = AtomicInteger()
        configure = { api ->
            api.rows = api.rows.map { it.copy(coverUrl = "https://images.example/original-cover") }
            api.headers = Headers.Builder().add("X-Cover-Fixture", "original").build()
            api.interceptorOverride = { chain ->
                assertEquals("https://images.example/original-cover", chain.request().url.toString())
                assertEquals("original", chain.request().header("X-Cover-Fixture"))
                requests.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(png().toResponseBody()).build()
            }
        }
        val owner = metadata().ownerKey
        val cover = SourceCatalogRepository(controller).search(owner, "cover-fixture", "query", 1).items.single().cover!!
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
        val images = SourceImageRepository(RuntimeEnvironment.getApplication(), true, controller::requireCurrent,
            managedArtwork = controller::copyManagedArtwork, broker = { error("Compiled covers must not use generic/account HTTP") })
        images.load(cover).use { assertTrue(it.file.readBytes().contentEquals(png())) }
        assertEquals(1, requests.get()); assertEquals(2, constructed.get())
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
        images.load(cover).close()
        assertEquals(1, requests.get()); assertEquals(2, constructed.get())
        disabled += owner
        assertTrue(runCatching { images.load(cover) }.isFailure)
        assertEquals(1, requests.get())
    }

    @Test fun managedArtworkUsesTheExistingUrlHeaderAndAuthorityValidation() = runBlocking<Unit> {
        val owner = metadata().ownerKey
        for (url in listOf("http://images.example/cover", "https://127.0.0.1/cover", "file:///private/cover")) {
            val arguments = buildJsonArray { add(buildJsonObject { put("url", url) }) }
            assertTrue(runCatching { controller.callWithReceipt(owner, "invalid-cover", SourceMethod.ARTWORK, arguments) }.isFailure)
        }
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
    }

    @Test fun actualSettingsIntrospectionClosesTheParserWhileTheOriginalSettingsAdmissionStaysHeld() = runBlocking<Unit> {
        val owner = metadata().ownerKey
        val installed = runtime.load(profile, owner)!!
        val admission = controller.freezeForSettings()
        val visit = runtime.openSettings(installed, transaction = { action ->
            val choice = decisions.value.choice(owner)
            check(profile == installed.profileId && choice.installed && choice.lifecycle == installed.installation.lifecycle)
            action()
        }, release = { admission.release() })
        try {
            assertEquals(listOf("domain"), visit.schema.fields.map { it.key })
            assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
            assertTrue(runCatching { SourceCatalogRepository(controller).search(owner, "settings-frozen", "query", 1) }.isFailure)
            visit.save(buildJsonObject { put("domain", "mirror.example") })
        } finally { visit.closeAndJoin() }
        preferences.open(profile, owner).use { assertEquals("mirror.example", KotatsuSourceConfig(it, metadata().originalName).get(
            org.koitharu.kotatsu.parsers.config.ConfigKey.Domain("books.example"))) }
        assertEquals(1, SourceCatalogRepository(controller).search(owner, "settings-released", "query", 1).items.size)
    }

    @OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
    @Test fun filterSnapshotsUseActualControllerAuthorityAndCannotCrossAChangedWindowOrRestoreBarrier() = runBlocking<Unit> {
        val calls = mutableListOf<Pair<Int, Set<String>>>()
        configure = { api ->
            api.filterCapabilities = MangaListFilterCapabilities(isMultipleTagsSupported = true, isSearchSupported = true, isSearchWithFiltersSupported = true)
            api.options = MangaListFilterOptions(availableTags = setOf(MangaTag("Action", "action", api.source), MangaTag("Romance", "romance", api.source)))
            api.getListOverride = { offset, _, filter -> calls += offset to filter.tags.map { it.key }.toSet(); api.rows }
        }
        val owner = metadata().ownerKey; val catalogue = SourceCatalogRepository(controller)
        val options = catalogue.filters(owner, "filter-fixture", profile)
        try {
            assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
            val selection = options.select(buildJsonObject { put("tags", buildJsonArray { add("action") }) }, "query")
            val page = catalogue.search(owner, "filter-fixture", "query", 1, filters = selection)
            val next = catalogue.search(owner, "filter-fixture", "query", 2, continuation = page.continuation, filters = selection)
            assertEquals(2, next.continuation!!.rawOffset)
            assertEquals(listOf(0 to setOf("action"), 1 to setOf("action")), calls)
            val changed = options.select(buildJsonObject { put("tags", buildJsonArray { add("romance") }) }, "query")
            assertTrue(runCatching { catalogue.search(owner, "filter-fixture", "query", 2, continuation = page.continuation, filters = changed) }.isFailure)
            assertEquals(2, calls.size)
            val other = inventory.sources.first { !it.broken && it.ownerKey != owner }
            assertTrue(runCatching { catalogue.search(other.ownerKey, "filter-fixture", "query", 1, filters = selection) }.isFailure)
            controller.pauseForProfileSwitch { preferences.pause() }
            preferences.resume(); controller.resumeAfterFailedProfileSwitch()
            assertTrue(runCatching { catalogue.search(owner, "filter-fixture", "query", 1, filters = selection) }.isFailure)
            assertEquals(2, calls.size)
        } finally { options.close() }
        catalogue.filters(owner, "filter-fixture", profile).close()
    }

    private suspend fun readerPages(): List<SourcePageImage> {
        val catalogue = SourceCatalogRepository(controller); val owner = metadata().ownerKey
        val item = catalogue.search(owner, "reader-fixture", "query", 1).items.single()
        val unit = catalogue.units(owner, "reader-fixture", item).single()
        return catalogue.pages(owner, "reader-fixture", unit)
    }

    private fun png() = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4////fwAJ+wP9KobjigAAAABJRU5ErkJggg==")
}

package com.anilili.data.extensions

import android.app.Application
import com.anilili.data.storage.MediaDatabase
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(NativeSourceTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class SourceSessionControllerTest {
    private val publishers = ConcurrentHashMap<String, FixtureExtensionPublisher>()
    private val envelopes = ConcurrentHashMap<String, ByteArray>()
    private val configurations = ConcurrentHashMap<String, JsonObject>()
    private val disabled = ConcurrentHashMap.newKeySet<String>()
    private val revision = MutableStateFlow(0)
    private val playing = MutableStateFlow(false)
    private val created = AtomicInteger()
    private val live = AtomicInteger()
    private val peak = AtomicInteger()
    private val entered = Channel<String>(Channel.UNLIMITED)
    @Volatile private var gate = CompletableDeferred<Unit>()
    private lateinit var registry: ExtensionRepositoryRegistry
    private lateinit var database: MediaDatabase
    private lateinit var server: MockWebServer
    private lateinit var primary: FixtureExtensionPublisher
    private lateinit var first: InstalledExtensionSource
    private lateinit var second: InstalledExtensionSource
    private var controller: SourceSessionController? = null
    @Volatile private var profile = "first-profile"
    private val code = """
        var count = 0;
        function getInfo(){return ++count}
        async function search(query, page, opts){
            if (query === 'catalogue-offset-fixture') return {items:(page === 1 ? ['a','a','hidden'] : ['b']).map(function(id){
                return {id:id,title:id+'-offset-'+opts.offset,url:'https://books.example/'+id,type:'novel',isAdult:id==='hidden'};
            }),hasMore:true};
            if (query === 'catalogue-fixture') return {items:[{id:'book',title:'native-'+page+'-'+opts.category,
                url:'https://books.example/book?sourceToken=private-fixture',type:'novel',cover:'https://images.example/cover'}],hasMore:true};
            var reply = await fetch(query);
            return {count:++count, setting:__settings['fixture-source'].token, body:await reply.text()};
        }
        function getDetail(url, opts){if(!opts || opts.category!=='dub') throw new Error('category fixture'); return {id:'book',title:'Book',url:url,type:'novel',chapters:[
            {id:'c1',title:'Chapter',url:'https://books.example/chapter#0',number:1.5}]};}
        function getChapters(url, opts){return getDetail(url, opts).chapters;}
        function getVideoSources(url, opts){
            if(url!=='private-video-locator' || opts.category!=='dub') throw new Error('video arguments');
            return [{url:'https://video.example/master.m3u8',container:'hls',kind:'dub',quality:opts.category,label:'stream-'+(++count)}];
        }
        function getChapterContent(url){
            if(url.endsWith('/illustrations')) return {html:"<p>Illustrated</p><img src='../image.png'>",title:'Chapter'};
            return {text:__settings['fixture-source'].token,title:'Chapter',nextUrl:''};
        }
    """.trimIndent()

    @Before fun open() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        check(context.getDatabasePath("source-controller.db").parentFile!!.let { it.isDirectory || it.mkdirs() })
        database = MediaDatabase(context, "source-controller.db")
        server = MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val origin = request.getHeader("X-Fixture-Origin")!!
                    val bytes = if (request.path!!.endsWith("manifest.json")) envelopes[origin] else publishers[origin]?.artifacts?.get(request.path)
                    return bytes?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(publishers.containsKey(request.url.host))
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).header("X-Fixture-Origin", request.url.host).build())
                .newBuilder().request(request).build()
        }.build()
        primary = FixtureExtensionPublisher()
        registry = ExtensionRepositoryRegistry(database, ExtensionFeedClient(client)) { primary.now + 100 }
        first = install(primary)
        second = install(FixtureExtensionPublisher("https://another-fixture.example/extensions/", scalar = 4))
    }

    private suspend fun install(publisher: FixtureExtensionPublisher, version: Int = 1, revoked: List<String> = emptyList()): InstalledExtensionSource {
        val hostname = URI(publisher.base).host
        publishers[hostname] = publisher
        envelopes[hostname] = publisher.publish(version, revoked = revoked, codeOverride = code)
        registry.add(publisher.trust)
        registry.refresh(publisher.base)
        val source = registry.cached(publisher.base)!!.feed.packages.single()
        return registry.commitPackage(registry.stagePackage(publisher.base, source.identity, source.entrySha256, 7, 22, "armeabi-v7a"), 7, 22, "armeabi-v7a")
    }

    @Test fun compiledSharedLinkMethodRejectsSignedBackendsBeforePreparingSourceCode() = runBlocking<Unit> {
        val runtime = runtime().also { controller = it }
        assertTrue(runCatching { SourceCatalogRepository(runtime).selectedLink(first.ownerKey, "selected-link",
            "https://books.example/title", profile) }.isFailure)
        assertEquals(0, created.get())
    }

    @Test fun originalLocatorAuthorityCannotBeReusedForAnotherSourceOrProfile() = runBlocking<Unit> {
        val runtime = runtime().also { controller = it }
        val original = runtime.callWithReceipt(first.ownerKey, "original-locator", SourceMethod.INFO).resources
        val before = created.get()
        assertTrue(runCatching { runtime.callWithReceipt(second.ownerKey, "foreign-locator", SourceMethod.INFO,
            expectedAuthority = original) }.isFailure)
        assertEquals(before, created.get())
        profile = "other-profile"
        assertTrue(runCatching { runtime.callWithReceipt(first.ownerKey, "retired-locator", SourceMethod.INFO,
            expectedAuthority = original) }.isFailure)
        assertEquals(before, created.get())
    }

    @Test fun aSignedBackendCannotForgeCompiledSourceBrowserActions() = runBlocking<Unit> {
        val raw = KotatsuBrowserRequired("FAKE", "https://books.example/verify".toHttpUrl(), KotatsuBrowserPurpose.ACTION)
        var closed = false
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement = throw raw
            override suspend fun close() { closed = true }
        } }).also { controller = it }
        val failure = runCatching { runtime.call(first.ownerKey, "forged-browser", SourceMethod.INFO) }.exceptionOrNull()
        assertSame(raw, failure); assertFalse(failure is SourceBrowserActionRequired); assertTrue(closed)
    }

    private fun runtime(conservative: Boolean = true, factory: SourceSessionFactory? = null): SourceSessionController = SourceSessionController(
        registry, conservative, 7, 22, "armeabi-v7a", { profile }, { it !in disabled },
        { configurations[it.baseUrl] ?: buildJsonObject { put("token", "$profile:${it.baseUrl}") } }, revision, playing,
        { File("src/main/assets/extensions/predecessor-bootstrap.js").readText() },
        { source ->
            created.incrementAndGet()
            peak.accumulateAndGet(live.incrementAndGet(), ::maxOf)
            object : QuickJsSourceHost {
                override suspend fun invoke(method: String, arguments: JsonElement): JsonElement {
                    assertEquals("fetch", method)
                    assertEquals(JsonPrimitive(source.sourceId), arguments.jsonObject["__src"])
                    val query = arguments.jsonObject.getValue("url").jsonPrimitive.content
                    entered.send(query)
                    if (query.startsWith("hold")) gate.await()
                    return buildJsonObject { put("status", 200); put("body", query) }
                }
                override fun close() { live.decrementAndGet() }
            }
        }, sessionFactory = factory,
    ).also { controller = it }

    @Test fun aPreparedBackendCannotRunAfterItsSourceWasDisabledDuringPreparation() = runBlocking<Unit> {
        val prepared = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger(); val closes = AtomicInteger()
        val runtime = runtime(factory = SourceSessionFactory { installed, _ ->
            assertEquals(first.ownerKey, installed.installation.ownerKey)
            prepared.complete(Unit); release.await()
            object : SourceSession {
                override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement {
                    calls.incrementAndGet(); return JsonPrimitive("must not execute")
                }
                override suspend fun close() { closes.incrementAndGet() }
            }
        })
        val request = async { runCatching { runtime.call(first.ownerKey, "prepared-backend", SourceMethod.INFO) } }
        withTimeout(5000) { prepared.await() }
        disabled += first.ownerKey; revision.value++
        release.complete(Unit)
        assertTrue(withTimeout(5000) { request.await() }.isFailure)
        assertEquals(0, calls.get()); assertEquals(1, closes.get())
        assertEquals(0, created.get()); assertEquals(0, live.get())
    }

    @Test fun signedBackendCannotUseTheSharedImageContractToMintNativeResourcesAndRejectedWorkIsJoined() = runBlocking<Unit> {
        val chapter = FixtureOwnedImageChapter()
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement = JsonNull
            override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation = SourceInvocation.NativeImages(chapter)
            override suspend fun close() = Unit
        } })
        val failure = runCatching { runtime.callWithReceipt(first.ownerKey, "image-forgery", SourceMethod.PAGES) }.exceptionOrNull()
        assertEquals("Typed native images require their original installed execution", failure?.message)
        assertEquals(0, chapter.bound); assertEquals(0, chapter.copies)
        assertTrue(chapter.closed); assertEquals(1, chapter.joined)
    }

    @Test fun signedBackendCannotAcquireTheInternalManagedArtworkOperation() = runBlocking<Unit> {
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> error("Managed artwork cannot prepare a signed backend") })
        val failure = runCatching { runtime.callWithReceipt(first.ownerKey, "artwork-forgery", SourceMethod.ARTWORK) }.exceptionOrNull()
        assertEquals("Managed artwork requires its compiled backend", failure?.message)
        assertEquals(0, created.get()); assertEquals(0, live.get())
    }

    @OptIn(org.koitharu.kotatsu.parsers.InternalParsersApi::class)
    @Test fun signedBackendCannotMintTypedCompiledFilterOptions() = runBlocking<Unit> {
        val source = object : org.koitharu.kotatsu.parsers.model.ParserMangaSource("FIXTURE", "Fixture", "en",
            org.koitharu.kotatsu.parsers.model.ContentType.MANGA, false) {}
        val compiled = CompiledInstalledSource("viewer", KotatsuSourceDescription(KotatsuSourceMetadata(source), 1796343643, "22e1c623c9"),
            com.anilili.data.settings.CompiledSourceChoice(), 0)
        val filters = KotatsuCatalogFilters.load(compiled, KotatsuCatalogTest.Api(source))
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement = JsonNull
            override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int) = SourceInvocation.Filters(filters)
            override suspend fun close() = Unit
        } })
        val failure = runCatching { runtime.callWithReceipt(first.ownerKey, "filter-forgery", SourceMethod.FILTERS) }.exceptionOrNull()
        assertEquals("Source filters require their original installed execution", failure?.message)
        assertTrue(runCatching { filters.bind(SourceResourceAuthority(compiled.installation, "viewer", compiled.authoritySha256, "c".repeat(64)), {}, {}) }.isFailure)
    }

    @Test fun signedBackendCannotMintTypedNativeVideoResources() = runBlocking<Unit> {
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement = JsonNull
            override suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation = SourceInvocation.NativeVideo(emptyList())
            override suspend fun close() = Unit
        } })
        val failure = runCatching { runtime.callWithReceipt(first.ownerKey, "native-forgery", SourceMethod.STREAMS) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("Typed native resources require installed native execution", failure?.message)
        val observed = runCatching { runtime.callWithReceipt(first.ownerKey, "observe-forgery", SourceMethod.STREAMS,
            onVideo = { fail("Forged native observation escaped") }) }.exceptionOrNull()
        assertTrue(observed is IllegalStateException)
        assertEquals(0, created.get())
    }

    @After fun close() = runBlocking<Unit> {
        controller?.close()
        assertEquals(0, live.get())
        server.shutdown(); database.close()
        RuntimeEnvironment.getApplication().deleteDatabase("source-controller.db")
    }

    private suspend fun search(runtime: SourceSessionController, source: InstalledExtensionSource, query: String,
        background: Boolean = false, route: String = query): JsonElement = runtime.call(source.ownerKey, route, SourceMethod.SEARCH,
        JsonArray(listOf(JsonPrimitive(query))), background, 10_000)

    private suspend fun next(): String = withTimeout(5000) { entered.receive() }

    private suspend fun cancelled(request: Deferred<*>) {
        val failure = withTimeout(5000) { runCatching { request.await() }.exceptionOrNull() }
        assertTrue("Expected explicit source retirement, got $failure", failure is SourceWorkCancelled)
    }

    @Test fun inventoryNeverLoadsCodeAndDisabledOrRevokedSourcesCannotStart() = runBlocking<Unit> {
        val runtime = runtime()
        assertEquals(2, registry.installedSources().size)
        assertEquals(0, created.get())
        disabled.add(first.ownerKey)
        try { runtime.call(first.ownerKey, "detail", SourceMethod.INFO); fail("Disabled source ran") } catch (_: IllegalStateException) { }
        disabled.clear()
        val hash = registry.loadInstalledPackage(first.ownerKey, 7, 22, "armeabi-v7a").artifacts.source.code.sha256
        envelopes[URI(primary.base).host] = primary.publish(2, revoked = listOf(hash), includeSource = false)
        registry.refresh(primary.base)
        try { runtime.call(first.ownerKey, "detail", SourceMethod.INFO); fail("Revoked source ran") } catch (_: IllegalArgumentException) { }
        assertEquals(0, created.get())
    }

    @Test fun boundResultsRejectForeignAndStaleAuthority() = runBlocking<Unit> {
        val runtime = runtime()
        val source = registry.loadInstalledPackage(first.ownerKey, 7, 22, "armeabi-v7a").artifacts.source
        val own = SourceCatalogOrigin(first.baseUrl, source).ref("book", com.anilili.data.model.MediaKind.NOVEL, null)
        val other = SourceCatalogOrigin(second.baseUrl, source).ref("book", com.anilili.data.model.MediaKind.NOVEL, null)
        try { runtime.callWithReceipt(first.ownerKey, "catalogue", SourceMethod.INFO, expectedMedia = other); fail("Foreign locator sent to source") }
        catch (_: IllegalArgumentException) { }
        try { runtime.callWithReceipt(first.ownerKey, "catalogue", SourceMethod.INFO, expectedMedia = own, expectedProfile = "another-profile"); fail("Foreign profile admitted") }
        catch (_: IllegalStateException) { }
        assertEquals(0, created.get())
        val result = runtime.callWithReceipt(first.ownerKey, "catalogue", SourceMethod.INFO, expectedMedia = own, expectedProfile = profile)
        assertEquals(first, result.installation)
        assertEquals(source.entrySha256, result.installation.entrySha256)
        assertEquals(source.identity, result.source.identity)
        assertEquals(JsonPrimitive(1), result.value)
        assertEquals("SourceCallResult", result.toString())
        assertEquals("SourceResourceAuthority", result.resources.toString())
        runtime.requireCurrent(result.resources)
        runtime.requireCurrent(result)
        configurations[first.baseUrl] = buildJsonObject { put("token", "private-new-configuration") }
        try { runtime.requireCurrent(result.resources); fail("Stale image authority accepted") } catch (_: IllegalStateException) { }
        try { runtime.requireCurrent(result); fail("Stale configuration receipt accepted") } catch (_: IllegalStateException) { }
        profile = "another-profile"
        try { runtime.requireCurrent(result); fail("Stale profile receipt accepted") } catch (_: IllegalStateException) { }
    }

    @Test fun catalogueContinuationAdvancesByRawRowsAndRejectsChangedWindowOrAccountBeforeExecution() = runBlocking<Unit> {
        val catalogue = SourceCatalogRepository(runtime())
        val firstPage = catalogue.search(first.ownerKey, "offset-window", "catalogue-offset-fixture", 1, "sub")
        val cursor = requireNotNull(firstPage.continuation)
        assertEquals(3, firstPage.items.size)
        assertEquals(1, firstPage.items.filter { it.isAdult == false }.distinctBy { it.ref.target }.size)
        assertEquals(3, cursor.rawOffset)
        val next = catalogue.search(first.ownerKey, "offset-window", "catalogue-offset-fixture", 2, "sub", cursor)
        assertEquals("b-offset-3", next.items.single().title)
        assertEquals(4, requireNotNull(next.continuation).rawOffset)
        val before = created.get()
        try { catalogue.search(first.ownerKey, "other-window", "catalogue-offset-fixture", 2, "sub", cursor); fail("Foreign window") }
        catch (_: IllegalArgumentException) { }
        configurations[first.baseUrl] = buildJsonObject { put("token", "changed-private-account") }
        try { catalogue.search(first.ownerKey, "offset-window", "catalogue-offset-fixture", 2, "sub", cursor); fail("Stale configuration") }
        catch (_: IllegalStateException) { }
        profile = "other-profile"
        try { catalogue.search(first.ownerKey, "offset-window", "catalogue-offset-fixture", 2, "sub", cursor); fail("Stale profile") }
        catch (_: IllegalStateException) { }
        assertEquals(before, created.get())
    }

    @Test fun typedCatalogueUsesNativeArgumentsAndCannotSendPrivateLocatorsToAnotherSourceOrProfile() = runBlocking<Unit> {
        val runtime = runtime()
        val catalogue = SourceCatalogRepository(runtime)
        val page = catalogue.search(first.ownerKey, "catalogue", "catalogue-fixture", 3, "dub")
        val item = page.items.single()
        val imageAuthority = requireNotNull(item.cover?.authority)
        runtime.requireCurrent(imageAuthority)
        assertEquals("native-3-dub", item.title)
        assertEquals(true, page.hasMore)
        val detail = catalogue.detail(first.ownerKey, "catalogue", item, "dub")
        val units = catalogue.units(first.ownerKey, "catalogue", item, "dub")
        assertEquals(detail.units!!.single().ref, units.single().ref)
        assertEquals("1.5", units.single().ordinal)
        val text = catalogue.text(first.ownerKey, "reader", units.single())
        assertEquals("first-profile:${first.baseUrl}", text.text)
        val textAuthority = requireNotNull(text.authority)
        runtime.requireCurrent(textAuthority)
        val illustratedUnit = units.single().let { SourceMediaUnit(it.profileId, it.configurationSha256, it.media, it.unitId,
            "https://books.example/chapters/illustrations", it.title, it.ordinal, it.season, it.scanlator, it.date, it.thumbnail, it.description, it.filler, it.unavailable) }
        val illustrated = catalogue.text(first.ownerKey, "reader", illustratedUnit)
        val illustration = requireNotNull(illustrated.illustrations.single().image)
        assertEquals("https://books.example/image.png", illustration.url)
        assertSame(illustrated.authority, illustration.authority)
        val illustrationAuthority = requireNotNull(illustration.authority)
        assertEquals(profile, illustrationAuthority.profileId)
        assertEquals(first.ownerKey, illustrationAuthority.installation.ownerKey)
        assertEquals(illustratedUnit.configurationSha256, illustrationAuthority.configurationSha256)
        runtime.requireCurrent(illustrationAuthority)
        val before = created.get()
        try { catalogue.detail(second.ownerKey, "catalogue", item); fail("Private locator reached another source") }
        catch (_: IllegalArgumentException) { }
        assertEquals(before, created.get())
        configurations[first.baseUrl] = buildJsonObject { put("token", "another-source-account") }
        try { runtime.requireCurrent(imageAuthority); fail("Stale image account accepted") } catch (_: IllegalStateException) { }
        try { runtime.requireCurrent(textAuthority); fail("Stale chapter text account accepted") } catch (_: IllegalStateException) { }
        try { runtime.requireCurrent(illustrationAuthority); fail("Stale illustration account accepted") } catch (_: IllegalStateException) { }
        try { catalogue.detail(first.ownerKey, "catalogue", item); fail("Old locator reached another source account") }
        catch (_: IllegalStateException) { }
        try { catalogue.text(first.ownerKey, "reader", units.single()); fail("Old chapter reached another source account") }
        catch (_: IllegalStateException) { }
        assertEquals(before, created.get())
        profile = "another-profile"
        try { catalogue.detail(first.ownerKey, "catalogue", item); fail("Private locator reached another profile") }
        catch (_: IllegalStateException) { }
        assertEquals(before, created.get())
    }

    @Test fun typedVideoStreamsUseOneVerifiedInvocationAndRetireWithConfiguration() = runBlocking<Unit> {
        val video = install(FixtureExtensionPublisher("https://video-fixture.example/extensions/", scalar = 5,
            contentKinds = listOf("MOVIE", "TV", "ANIME"), capabilities = listOf("search", "detail", "episodes", "streams")))
        val runtime = runtime(); val catalogue = SourceCatalogRepository(runtime)
        val receipt = runtime.callWithReceipt(video.ownerKey, "video", SourceMethod.INFO)
        val origin = SourceCatalogOrigin(video.baseUrl, receipt.source, profile, receipt.configurationSha256, receipt.resources)
        val media = origin.ref("movie", com.anilili.data.model.MediaKind.MOVIE, null)
        val unit = SourceMediaUnit(profile, receipt.configurationSha256, media, "movie-unit", "private-video-locator", "Movie",
            null, null, null, null, null, null, null, null)
        val before = created.get()
        val result = catalogue.streams(video.ownerKey, "video", unit, "dub")
        assertEquals(before + 1, created.get()); assertEquals(1, result.sources.size)
        assertEquals("stream-1", result.sources.single().label); assertEquals("dub", result.sources.single().quality)
        assertEquals(video, result.authority.installation); assertEquals(receipt.configurationSha256, result.authority.configurationSha256)
        assertEquals(profile, result.authority.profileId); runtime.requireCurrent(result.authority)
        assertEquals("SourceVideoResult", result.toString())
        val observed = mutableListOf<SourceVideoResult>()
        catalogue.observeStreams(video.ownerKey, "video-observe", unit, "dub") { observed += it }
        assertEquals(1, observed.size)
        // The final request reference retires its script host; observation gets one fresh session.
        assertEquals(before + 2, created.get())
        assertEquals("stream-1", observed.single().sources.single().label)
        runtime.requireCurrent(observed.single().authority)
        try { catalogue.streams(second.ownerKey, "video", unit, "dub"); fail("Video locator sent to another source") } catch (_: IllegalArgumentException) { }
        configurations[video.baseUrl] = buildJsonObject { put("token", "private-new-video-account") }
        try { runtime.requireCurrent(result.authority); fail("Old video authority retained") } catch (_: IllegalStateException) { }
        try { catalogue.streams(video.ownerKey, "video", unit, "dub"); fail("Old private video locator reused") } catch (_: IllegalStateException) { }
    }

    @Test fun conservativeAdmissionWaitsForCloseAndForegroundPreemptsBackground() = runBlocking<Unit>(Dispatchers.Default) {
        val runtime = runtime()
        val background = async { search(runtime, first, "hold-background", background = true) }
        assertEquals("hold-background", next())
        assertFalse(runtime.foregroundBusy.value)
        assertEquals(JsonPrimitive(1), runtime.call(second.ownerKey, "detail", SourceMethod.INFO))
        cancelled(background)
        assertEquals(1, peak.get())
        assertEquals(0, live.get())
    }

    @Test fun twoContextsAreIsolatedAndNoThirdContextIsCreated() = runBlocking<Unit> {
        val third = install(FixtureExtensionPublisher("https://third-fixture.example/extensions/"))
        val runtime = runtime(conservative = false)
        val one = async { search(runtime, first, "hold-one") }
        assertEquals("hold-one", next())
        assertTrue(runtime.foregroundBusy.value)
        val two = async { search(runtime, second, "hold-two") }
        assertEquals("hold-two", next())
        val three = async { runtime.call(third.ownerKey, "third", SourceMethod.INFO) }
        assertEquals(2, live.get())
        gate.complete(Unit)
        assertEquals(JsonPrimitive("first-profile:${first.baseUrl}"), one.await().jsonObject["setting"])
        assertEquals(JsonPrimitive("first-profile:${second.baseUrl}"), two.await().jsonObject["setting"])
        assertEquals(JsonPrimitive(1), three.await())
        assertFalse(runtime.foregroundBusy.value)
        assertEquals(2, peak.get())
        assertEquals(3, created.get())
    }

    @Test fun concurrentCallsShareOneSourceLoadAndRouteCancellationReleasesQueuedWork() = runBlocking<Unit>(Dispatchers.Default) {
        val runtime = runtime()
        val one = async { search(runtime, first, "hold-one", route = "reader") }
        assertEquals("hold-one", next())
        val two = async(start = CoroutineStart.UNDISPATCHED) { runtime.call(first.ownerKey, "same-source", SourceMethod.INFO) }
        gate.complete(Unit)
        assertEquals(JsonPrimitive(1), one.await().jsonObject["count"])
        assertEquals(JsonPrimitive(2), two.await())
        assertEquals(1, created.get())
        gate = CompletableDeferred()
        val pending = async { search(runtime, first, "hold-reader", route = "reader") }
        assertEquals("hold-reader", next())
        val otherRoute = async(start = CoroutineStart.UNDISPATCHED) { runtime.call(first.ownerKey, "details", SourceMethod.INFO) }
        runtime.cancelRoute("reader")
        cancelled(pending)
        assertEquals(JsonPrimitive(1), otherRoute.await())
        assertEquals(0, live.get())
    }

    @Test fun queueIsBoundedAndCancellingWaitingRoutesDoesNotInterruptTheActiveSource() = runBlocking<Unit>(Dispatchers.Default) {
        val runtime = runtime()
        val running = async { search(runtime, first, "hold-active") }
        assertEquals("hold-active", next())
        val pending = (0 until 8).map { async(start = CoroutineStart.UNDISPATCHED) {
            runtime.call(first.ownerKey, "queued", SourceMethod.INFO)
        } }
        try { runtime.call(second.ownerKey, "overflow", SourceMethod.INFO); fail("Unbounded source queue") } catch (_: SourceQueueFull) { }
        runtime.cancelRoute("queued")
        pending.forEach { cancelled(it) }
        assertTrue(running.isActive)
        gate.complete(Unit)
        assertEquals(JsonPrimitive(1), running.await().jsonObject["count"])
        assertEquals(1, created.get())
    }

    @Test fun uninstallCancelsAnActiveSourceWithoutLoadingTheOtherInstalledSources() = runBlocking<Unit> {
        val runtime = runtime()
        val request = async { search(runtime, first, "hold-uninstall") }
        assertEquals("hold-uninstall", next())
        registry.uninstallSource(first.ownerKey, first.lifecycle)
        cancelled(request)
        assertEquals(1, created.get())
        assertEquals(JsonPrimitive(1), runtime.call(second.ownerKey, "other", SourceMethod.INFO))
    }

    @Test fun changedConfigurationAndProfileRetireTheOldContext() = runBlocking<Unit> {
        val runtime = runtime()
        val request = async { search(runtime, first, "hold-configuration") }
        assertEquals("hold-configuration", next())
        configurations[first.baseUrl] = buildJsonObject { put("token", "new-source-fixture") }
        revision.value++
        cancelled(request)
        profile = "second-profile"
        revision.value++
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "new-profile", SourceMethod.INFO))
        assertEquals(1, peak.get())
    }

    @Test fun removingARepositoryRetainsTheAlreadyInstalledActiveSource() = runBlocking<Unit> {
        val runtime = runtime()
        val request = async { search(runtime, first, "hold-repository") }
        assertEquals("hold-repository", next())
        registry.remove(primary.base)
        gate.complete(Unit)
        assertEquals(JsonPrimitive(1), request.await().jsonObject["count"])
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "offline", SourceMethod.INFO))
    }

    @Test fun disableCancelsAnActiveContextAndDoesNotRunAgainUntilExplicitlyEnabled() = runBlocking<Unit> {
        val runtime = runtime()
        val request = async { search(runtime, first, "hold-disable") }
        assertEquals("hold-disable", next())
        disabled.add(first.ownerKey); revision.value++
        cancelled(request)
        try { runtime.call(first.ownerKey, "disabled", SourceMethod.INFO); fail("Disabled source restarted") } catch (_: IllegalStateException) { }
        assertEquals(1, created.get())
        disabled.clear(); revision.value++
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "enabled", SourceMethod.INFO))
    }

    @Test fun updateAndPublisherRevocationRetireTheirExactInstalledContext() = runBlocking<Unit> {
        val runtime = runtime()
        val request = async { search(runtime, first, "hold-update") }
        assertEquals("hold-update", next())
        first = install(primary, version = 2)
        cancelled(request)
        val updated = async { search(runtime, first, "hold-key") }
        assertEquals("hold-key", next())
        registry.updateTrust(primary.trust, primary.trust.copy(revokedKeyIds = primary.trust.publicKeys.keys))
        cancelled(updated)
        assertEquals(JsonPrimitive(1), runtime.call(second.ownerKey, "independent-publisher", SourceMethod.INFO))
    }

    @Test fun switchingProfilesCancelsThePreviousProfilesWork() = runBlocking<Unit> {
        val runtime = runtime()
        val old = async { search(runtime, first, "hold-profile") }
        assertEquals("hold-profile", next())
        profile = "second-profile"; revision.value++
        cancelled(old)
        gate.complete(Unit)
        assertEquals(JsonPrimitive("second-profile:${first.baseUrl}"), search(runtime, first, "new-profile").jsonObject["setting"])
    }

    @Test fun ordinaryPlaybackPreemptsBackgroundSourceWorkAndPreventsItsRestart() = runBlocking<Unit> {
        val runtime = runtime()
        val old = async { search(runtime, first, "hold-background", background = true) }
        assertEquals("hold-background", next())
        playing.value = true
        cancelled(old)
        val refused = async { search(runtime, second, "background-restart", background = true) }
        cancelled(refused)
        assertEquals(1, created.get())
        assertEquals(JsonPrimitive(1), runtime.call(second.ownerKey, "explicit-details", SourceMethod.INFO))
        playing.value = false
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "background-resumed", SourceMethod.INFO, background = true))
    }

    @Test fun profileHandoffDrainsActiveAndQueuedSourcesAndFailedSwitchCanResumeFreshWork() = runBlocking<Unit>(Dispatchers.Default) {
        val runtime = runtime()
        val receipt = runtime.callWithReceipt(first.ownerKey, "receipt-before-handoff", SourceMethod.INFO)
        val active = async { search(runtime, first, "hold-handoff") }; assertEquals("hold-handoff", next())
        val queued = async(start = CoroutineStart.UNDISPATCHED) { search(runtime, second, "queued-handoff") }
        withTimeout(5000) { runtime.pauseForProfileSwitch() }
        cancelled(active); cancelled(queued); assertEquals(0, live.get())
        assertTrue(runCatching { runtime.call(first.ownerKey, "paused", SourceMethod.INFO) }.isFailure)
        assertTrue(runCatching { runtime.requireCurrent(receipt) }.isFailure)
        gate.complete(Unit)
        runtime.resumeAfterFailedProfileSwitch()
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "retry-after-failed-switch", SourceMethod.INFO))
        runtime.requireCurrent(receipt)
        runtime.close(); runtime.resumeAfterFailedProfileSwitch()
        assertTrue(runCatching { runtime.call(first.ownerKey, "closed-stays-closed", SourceMethod.INFO) }.isFailure)
        assertTrue(runCatching { runtime.requireCurrent(receipt) }.isFailure)
    }

    @Test fun sourceSettingsDrainActiveAndQueuedWorkAndCannotReleaseAnotherBarrier() = runBlocking<Unit>(Dispatchers.Default) {
        val runtime = runtime()
        val receipt = runtime.callWithReceipt(first.ownerKey, "receipt-before-settings", SourceMethod.INFO)
        val active = async { search(runtime, first, "hold-settings") }; assertEquals("hold-settings", next())
        val queued = async(start = CoroutineStart.UNDISPATCHED) { search(runtime, second, "queued-settings") }
        val settings = withTimeout(5000) { runtime.freezeForSettings() }
        cancelled(active); cancelled(queued); assertEquals(0, live.get())
        assertTrue(runCatching { runtime.call(first.ownerKey, "settings-open", SourceMethod.INFO) }.isFailure)
        assertTrue(runCatching { runtime.requireCurrent(receipt) }.isFailure)
        runtime.pauseForProfileSwitch()
        settings.release()
        assertTrue(runCatching { runtime.call(first.ownerKey, "profile-still-paused", SourceMethod.INFO) }.isFailure)
        runtime.resumeAfterFailedProfileSwitch()
        runtime.requireCurrent(receipt)
        val another = runtime.freezeForSettings()
        settings.release() // Late disposal of the old visit cannot resume this new visit.
        assertTrue(runCatching { runtime.call(first.ownerKey, "second-settings-open", SourceMethod.INFO) }.isFailure)
        another.release()
        assertEquals(JsonPrimitive(1), runtime.call(first.ownerKey, "settings-closed", SourceMethod.INFO))
    }

    @Test fun cancellingSettingsAdmissionStillWaitsForSourceCleanupBeforeUnfreezing() = runBlocking<Unit>(Dispatchers.Default) {
        val cleanup = CompletableDeferred<Unit>(); val releaseCleanup = CompletableDeferred<Unit>()
        val called = CompletableDeferred<Unit>(); val hold = java.util.concurrent.atomic.AtomicBoolean(true)
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement {
                if (!hold.get()) return JsonPrimitive("fresh")
                called.complete(Unit); awaitCancellation()
            }
            override suspend fun close() { cleanup.complete(Unit); releaseCleanup.await() }
        } })
        val active = async { runtime.call(first.ownerKey, "hold-cleanup", SourceMethod.INFO) }
        withTimeout(5000) { called.await() }
        val settings = async { runtime.freezeForSettings() }
        withTimeout(5000) { cleanup.await() }
        settings.cancel()
        assertTrue(runCatching { runtime.call(second.ownerKey, "cleanup-still-running", SourceMethod.INFO) }.isFailure)
        hold.set(false); releaseCleanup.complete(Unit)
        withTimeout(5000) { settings.join() }; cancelled(active)
        assertEquals(JsonPrimitive("fresh"), runtime.call(first.ownerKey, "after-cancelled-settings", SourceMethod.INFO))
    }

    @Test fun aQueuedTimeoutLeavesTheActiveSourceAloneAndCloseDrainsAllContexts() = runBlocking<Unit> {
        val runtime = runtime()
        val active = async { search(runtime, first, "hold-active") }
        assertEquals("hold-active", next())
        try {
            runtime.call(second.ownerKey, "queued-timeout", SourceMethod.INFO, timeoutMillis = 50)
            fail("Queued request did not time out")
        } catch (_: TimeoutCancellationException) { }
        assertTrue(active.isActive)
        assertEquals(1, created.get())
        runtime.close()
        cancelled(active)
        assertEquals(0, live.get())
        try { runtime.call(first.ownerKey, "closed", SourceMethod.INFO); fail("Closed controller restarted") } catch (_: IllegalStateException) { }
    }

    @Test fun profileFreezeRevokesPrivateIoBeforeWaitingForSourceCleanup() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>(); val releaseIo = CompletableDeferred<Unit>()
        val revoked = CompletableDeferred<Unit>(); var fallback = false
        val runtime = runtime(factory = SourceSessionFactory { _, _ -> object : SourceSession {
            override suspend fun call(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): JsonElement {
                entered.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { releaseIo.await() } }
            }
            override suspend fun close() { }
        } })
        val active = async { runtime.call(first.ownerKey, "native-private-io", SourceMethod.INFO) }
        withTimeout(5000) { entered.await() }
        val rescue = launch {
            try { withTimeout(5000) { revoked.await() } }
            catch (_: TimeoutCancellationException) { fallback = true; releaseIo.complete(Unit) }
        }
        runtime.pauseForProfileSwitch { revoked.complete(Unit); releaseIo.complete(Unit) }
        rescue.join(); cancelled(active); assertFalse("Source drain waited before revoking private IO", fallback)
    }
}

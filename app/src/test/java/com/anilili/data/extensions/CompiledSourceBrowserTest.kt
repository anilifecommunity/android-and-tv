package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.webkit.*
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.settings.CompiledSourceChoices
import com.anilili.data.storage.MediaDatabase
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.merge
import okhttp3.Headers
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSslErrorHandler

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CompiledSourceBrowserTest {
    private val application get() = RuntimeEnvironment.getApplication()
    @Volatile private var profile = "viewer"
    private val choices = MutableStateFlow(CompiledSourceChoices())
    private val revision = MutableStateFlow(0)
    private val disabled = ConcurrentHashMap.newKeySet<String>()
    private val created = CopyOnWriteArrayList<Browser>()
    private val contexts = CopyOnWriteArrayList<KotatsuLoaderContext>()
    private val releases = AtomicInteger()
    private var openingGate = CompletableDeferred(Unit)
    private var closingGate = CompletableDeferred(Unit)
    private val enteredClose = CompletableDeferred<Unit>()
    private lateinit var scope: CoroutineScope
    private lateinit var preferences: NativeSourcePreferences
    private lateinit var database: MediaDatabase
    private lateinit var runtime: CompiledSourceRuntime
    private lateinit var controller: SourceSessionController
    private lateinit var metadata: KotatsuSourceMetadata

    private inner class Browser(val owner: NativeSourcePreferences.NativePreferenceContext, val request: Request) : PluginBrowserSession {
        override val view = WebView(owner)
        val seen = CopyOnWriteArrayList<Pair<Request, Boolean>>()
        @Volatile var closes = 0
        override suspend fun beforeRequest(request: Request, relevant: Boolean) { owner.requireCurrent(); seen += request to relevant }
        override suspend fun close(): Unit = withContext(NonCancellable + Dispatchers.Main.immediate) {
            enteredClose.complete(Unit); closingGate.await()
            view.stopLoading(); view.destroy(); closes++
            Unit
        }
    }
    private val factory = PluginBrowserFactory { context, request ->
        val owner = context as NativeSourcePreferences.NativePreferenceContext
        assertSame(context, context.applicationContext)
        val browser = Browser(owner, request).also { created += it }
        var published = false
        try {
            openingGate.await(); published = true; browser
        } finally { if (!published) withContext(NonCancellable) { browser.close() } }
    }
    @Before fun open() {
        application.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        application.deleteDatabase("compiled-browser-test.db")
        database = MediaDatabase(application, "compiled-browser-test.db")
        preferences = NativeSourcePreferences(application) { profile }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val inventory = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        metadata = inventory.sources.first { !it.broken && it.locale == "en" && it.contentType == "MANGA" }
        runtime = CompiledSourceRuntime(preferences, { inventory }, { choices.value }, { profile }, true,
            userAgent = { "Fallback UA" }, parserFactory = { context, source ->
                contexts += context
                KotatsuCatalogTest.Api(source).also { it.headers = Headers.Builder().add("User-Agent", "Selected source UA").build() }
            }, browserFactory = { factory })
        controller = SourceSessionController(ExtensionRepositoryRegistry(database), true, 8, 35, "arm64-v8a", { profile },
            { it !in disabled }, { error("No signed settings") }, merge(choices, revision), MutableStateFlow(false),
            { error("No signed bootstrap") }, compiledRuntime = runtime)
    }
    @After fun close() {
        openingGate.complete(Unit); closingGate.complete(Unit)
        val drained = scope.async { controller.close() }; pump { drained.isCompleted }; runBlocking { drained.await() }
        preferences.pause(); scope.cancel(); pump { scope.coroutineContext.job.isCompleted }
        assertTrue(created.all { it.closes == 1 && shadowOf(it.view).wasDestroyCalled() })
        database.close(); application.deleteDatabase("compiled-browser-test.db")
    }
    private fun pump(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("Compiled source browser did not reach the expected lifecycle state")
    }
    private fun start() = scope.async {
        val installed = requireNotNull(runtime.load(profile, metadata.ownerKey))
        val admission = controller.freezeForSettings()
        runtime.openBrowser(installed, controller::retainCompiledBrowser) { releases.incrementAndGet(); admission.release() }
    }
    private fun ready(): CompiledSourceBrowserVisit {
        val pending = start(); pump { pending.isCompleted }; return runBlocking { pending.await() }
    }
    private fun drain(visit: CompiledSourceBrowserVisit) {
        val pending = scope.async { visit.closeAndJoin() }; pump { pending.isCompleted }; runBlocking { pending.await() }
    }
    private fun request(url: String, main: Boolean = false) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    @Test fun websiteUsesOriginalParserHeadersAndPrivateOwnerAfterParserHasClosed() {
        val visit = ready(); val browser = created.single()
        assertEquals("https://books.example/", browser.request.url.toString())
        assertEquals("Selected source UA", browser.view.settings.userAgentString)
        assertEquals(metadata.ownerKey, browser.owner.stamp().packageKey)
        assertTrue(contexts.all { runCatching { it.requireCurrent() }.isFailure })
        browser.owner.requireCurrent()
        assertFalse(browser.view.settings.allowFileAccess); assertFalse(browser.view.settings.allowContentAccess)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, browser.view.settings.mixedContentMode)
        val client = shadowOf(browser.view).webViewClient
        assertNull(client.shouldInterceptRequest(browser.view, request("https://books.example/account", true)))
        assertEquals(true, browser.seen.single().second)
        assertNotNull(client.shouldInterceptRequest(browser.view, request("file:///private")))
        assertTrue(client.shouldOverrideUrlLoading(browser.view, "intent://outside"))
        val close = scope.async { visit.closeAndJoin() }; pump { close.isCompleted }; runBlocking { close.await() }
        assertEquals(1, releases.get()); assertEquals(1, browser.closes)
        assertTrue(runCatching { browser.owner.requireCurrent() }.isFailure)
        val catalogue = scope.async { controller.call(metadata.ownerKey, "after-browser", SourceMethod.INFO) }
        pump { catalogue.isCompleted }; runBlocking { catalogue.await() }
    }

    @Test fun profileBarrierJoinsPendingFactoryCreationAndCannotBeUnpausedByItsLateRelease() {
        openingGate = CompletableDeferred()
        val pending = start(); pump { created.isNotEmpty() }
        val barrier = scope.async { controller.pauseForProfileSwitch { preferences.pause() } }
        pump { barrier.isCompleted && pending.isCompleted }
        runBlocking { barrier.await() }
        assertTrue(pending.isCancelled); assertEquals(1, created.single().closes); assertEquals(1, releases.get())
        val forbidden = scope.async { runCatching { controller.call(metadata.ownerKey, "paused", SourceMethod.INFO) } }
        pump { forbidden.isCompleted }; assertTrue(runBlocking { forbidden.await() }.isFailure)
    }

    @Test fun actualCleanupBlocksProfileBarrierAndLateCallbacksUntilViewRetirement() {
        closingGate = CompletableDeferred()
        val visit = ready(); val browser = created.single(); val client = shadowOf(browser.view).webViewClient
        val barrier = scope.async { controller.pauseForProfileSwitch { preferences.pause() } }
        pump { enteredClose.isCompleted }
        assertFalse(barrier.isCompleted); assertEquals(0, releases.get()); assertEquals(0, browser.closes)
        assertTrue(visit.state.value.closed)
        assertNotNull(client.shouldInterceptRequest(browser.view, request("https://books.example/account", true)))
        assertTrue(browser.seen.isEmpty())
        closingGate.complete(Unit); pump { barrier.isCompleted }; runBlocking { barrier.await() }
        assertEquals(1, releases.get()); assertEquals(1, browser.closes)
    }

    @Test fun sourceDisableRemoveAndPrivateConfigurationChangeRetireVisibleVisits() {
        val disabledVisit = ready()
        disabled += metadata.ownerKey; revision.value++
        pump { disabledVisit.state.value.closed && releases.get() == 1 }
        drain(disabledVisit)
        disabled.clear(); revision.value++
        val removed = ready()
        choices.value = choices.value.change(metadata.ownerKey, false, 1)
        pump { removed.state.value.closed && releases.get() == 2 }
        drain(removed)
        choices.value = choices.value.change(metadata.ownerKey, true, 2)
        val configured = ready()
        preferences.open(profile, metadata.ownerKey, NativePreferencePurpose.USER_SETTINGS).use { writer ->
            assertTrue(writer.getSharedPreferences(KotatsuSourceConfig.namespace(metadata.originalName), Context.MODE_PRIVATE).edit()
                .putString("domain", "changed.example").commit())
        }
        pump { configured.state.value.closed && releases.get() == 3 }
        drain(configured)
    }

    @Test fun directUnadmittedVisitCannotCreateAViewOrGainAControllerBrowserSlot() {
        val installed = runBlocking { requireNotNull(runtime.load(profile, metadata.ownerKey)) }
        val owner = preferences.open(profile, metadata.ownerKey)
        val visit = CompiledSourceBrowserVisit(installed, owner, factory,
            Request.Builder().url("https://books.example/").build(), "Selected source UA", {})
        assertTrue(runBlocking { runCatching { controller.retainCompiledBrowser(visit) }.isFailure })
        assertTrue(runBlocking { runCatching { visit.open() }.isFailure })
        runBlocking { visit.closeAndJoin() }; assertTrue(created.isEmpty())
    }

    @Test fun websiteTlsFailureCancelsRatherThanProceedingAndKeepsAnActionableState() {
        val visit = ready(); val browser = created.single()
        val handler = ReflectionHelpers.newInstance(SslErrorHandler::class.java)
        shadowOf(browser.view).webViewClient.onReceivedSslError(browser.view, handler, null)
        val shadow = Shadow.extract<ShadowSslErrorHandler>(handler)
        assertTrue(shadow.wasCancelCalled()); assertFalse(shadow.wasProceedCalled())
        assertTrue(visit.state.value.message!!.contains("secure connection"))
    }

    @Test fun supportedRendererLossRetiresOnlyTheOwnedBrowser() {
        if (android.os.Build.VERSION.SDK_INT < 26) return // capability is deliberately newer-only
        val visit = ready(); val browser = created.single()
        val detail = object : RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
        }
        assertTrue(shadowOf(browser.view).webViewClient.onRenderProcessGone(browser.view, detail))
        drain(visit)
        assertEquals(1, browser.closes); assertEquals(1, releases.get())
        assertTrue(visit.state.value.message!!.contains("stopped responding"))
    }
}

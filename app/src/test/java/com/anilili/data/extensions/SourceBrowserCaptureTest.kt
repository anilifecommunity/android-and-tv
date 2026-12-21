package com.anilili.data.extensions

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.anilili.data.auth.SecureTokenStore
import com.anilili.data.settings.CompiledSourceChoices
import com.anilili.data.storage.MediaDatabase
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.util.concurrent.CopyOnWriteArrayList
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Headers
import okhttp3.Request
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Actual capture/context ownership with a fake browser transport. Chromium remains tester-owned. */
@RunWith(NativeSourceTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SourceBrowserCaptureTest {
    private val application get() = RuntimeEnvironment.getApplication()
    @Volatile private var profile = "viewer"
    private lateinit var storage: NativeSourcePreferences
    private lateinit var owner: NativeSourcePreferences.NativePreferenceContext
    private lateinit var scope: CoroutineScope
    private lateinit var capture: SourceBrowserCapture
    private val created = CopyOnWriteArrayList<Browser>()
    private val seen = CopyOnWriteArrayList<Pair<Request, Boolean>>()
    private val expressions = CopyOnWriteArrayList<String>()
    private var answer: String? = "true"
    private var closeGate = CompletableDeferred(Unit)
    private val enteredClose = CompletableDeferred<Unit>()

    private inner class Browser(context: Context) : PluginBrowserSession {
        val callbacks = CopyOnWriteArrayList<ValueCallback<String>>()
        override val view = object : WebView(context) {
            override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
                expressions += script
                if (callback != null) {
                    callbacks += callback
                    answer?.let { callback.onReceiveValue(it) }
                }
            }
        }
        @Volatile var closes = 0
        override suspend fun beforeRequest(request: Request, relevant: Boolean) {
            owner.requireCurrent(); seen += request to relevant
        }
        override suspend fun close() = withContext(Dispatchers.Main.immediate) {
            enteredClose.complete(Unit); closeGate.await()
            view.stopLoading(); view.destroy(); closes++
            Unit
        }
    }
    private val factory = PluginBrowserFactory { context, request ->
        assertSame(owner, context); assertEquals("https://books.example/page", request.url.toString())
        Browser(context).also { created += it }
    }

    @Before fun open() {
        application.getSharedPreferences(SecureTokenStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        storage = NativeSourcePreferences(application) { profile }
        owner = storage.open(profile, "a".repeat(64))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        capture = SourceBrowserCapture(owner, factory, "Fallback UA", owner::requireCurrent)
    }
    @After fun close() {
        closeGate.complete(Unit); capture.close(); scope.cancel()
        pump { scope.coroutineContext.job.isCompleted }
        runBlocking { capture.closeAndJoin() }; owner.close()
        assertTrue(created.all { it.closes == 1 && shadowOf(it.view).wasDestroyCalled() })
    }
    private fun pump(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("Source browser did not reach the expected lifecycle state")
    }
    private fun start(config: InterceptionConfig = InterceptionConfig(8000, maxRequests = 1),
        headers: Headers = Headers.Builder().add("User-Agent", "Original source UA").build()) = scope.async {
        capture.capture("https://books.example/page", headers, config)
    }
    private fun browser(): Browser {
        pump { created.any { shadowOf(it.view).webViewClient != null } }
        return created.single()
    }
    private fun request(url: String, method: String = "GET", headers: Map<String, String> = emptyMap()) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(url)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = method
        override fun getRequestHeaders() = headers
    }

    @Test fun originalRequestMetadataAndUaArePreservedWithoutInventingPostBodies() {
        val operation = start(InterceptionConfig(8000, 1, Regex("/chapter")))
        val browser = browser(); val client = shadowOf(browser.view).webViewClient
        assertEquals("Original source UA", browser.view.settings.userAgentString)
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            assertFalse(client.shouldOverrideUrlLoading(browser.view, request("https://books.example/next")))
            assertTrue(client.shouldOverrideUrlLoading(browser.view, request("file:///private")))
        } else {
            assertFalse(client.shouldOverrideUrlLoading(browser.view, "https://books.example/next"))
            assertTrue(client.shouldOverrideUrlLoading(browser.view, "file:///private"))
        }
        assertNotNull(client.shouldInterceptRequest(browser.view, request("http://127.0.0.1/private")))
        assertNull(client.shouldInterceptRequest(browser.view, request("https://cdn.example/ignored")))
        val url = "https://cdn.example/chapter?token=fixture"
        assertNull(client.shouldInterceptRequest(browser.view, request(url, "POST", mapOf("X-Source" to "original"))))
        pump { operation.isCompleted }
        val result = runBlocking { operation.await() }.single()
        assertEquals(url, result.url); assertEquals("POST", result.method)
        assertEquals(mapOf("X-Source" to "original"), result.headers); assertNull(result.body)
        assertTrue(result.timestamp > 0)
        assertEquals(1, browser.closes)
        assertTrue(seen.any { it.first.url.toString() == url && it.second })
        assertTrue(seen.all { it.first.method == "GET" && it.first.body == null })
        val count = seen.size
        assertNotNull(client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter?late=true")))
        assertEquals(count, seen.size)
    }

    @Test fun predicateDataIsJsonQuotedAndActualPageScriptIsExplicit() {
        val operation = start(InterceptionConfig(8000, 1, filterScript = "return request.headers['X-Test'].includes('injected');",
            pageScript = "globalThis.explicitSourceScript = true;"))
        val browser = browser(); val client = shadowOf(browser.view).webViewClient
        client.onPageFinished(browser.view, "https://books.example/page")
        val hostileData = "\");globalThis.injected=1;//"
        client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter", headers = mapOf("X-Test" to hostileData)))
        pump { operation.isCompleted }; runBlocking { operation.await() }
        assertTrue(expressions.contains("globalThis.explicitSourceScript = true;"))
        val expression = expressions.single { it.startsWith("(function(request)") }
        val scripts = SourceScriptEvaluator {}
        try {
            assertEquals("[true,\"undefined\"]", runBlocking {
                scripts.evaluate("const result = $expression; JSON.stringify([result, typeof globalThis.injected]);", 2000)
            })
        } finally { runBlocking { scripts.closeAndJoin() } }
        val count = expressions.size
        client.onPageFinished(browser.view, "https://books.example/page")
        assertEquals(count, expressions.size)
    }

    @Test fun cancellationDuringPredicateWaitsForActualCloseAndRejectsLateCallbacks() {
        answer = null; closeGate = CompletableDeferred()
        val operation = start(InterceptionConfig(8000, 1, filterScript = "return true;"))
        val browser = browser(); val client = shadowOf(browser.view).webViewClient
        client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter"))
        pump { browser.callbacks.isNotEmpty() }
        operation.cancel()
        val drain = scope.async { capture.closeAndJoin() }
        pump { enteredClose.isCompleted }
        assertFalse(operation.isCompleted); assertFalse(drain.isCompleted); assertEquals(0, browser.closes)
        browser.callbacks.single().onReceiveValue("true")
        val count = seen.size
        assertNotNull(client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter?late=true")))
        assertEquals(count, seen.size)
        closeGate.complete(Unit); pump { operation.isCompleted && drain.isCompleted }
        runBlocking { drain.await() }; assertTrue(operation.isCancelled); assertEquals(1, browser.closes)
    }

    @Test fun queuedCaptureCannotOpenUntilPriorBrowserHasActuallyRetired() {
        closeGate = CompletableDeferred()
        val first = start(); val browser = browser()
        shadowOf(browser.view).webViewClient.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter"))
        pump { enteredClose.isCompleted }
        val queued = start()
        // The second worker can be scheduled, but it must remain behind cleanup's serial lease.
        pump { queued.isActive }
        assertEquals(1, created.size); assertFalse(first.isCompleted)
        closeGate.complete(Unit); pump { created.size == 2 }
        val next = created.last()
        pump { shadowOf(next.view).webViewClient != null }
        shadowOf(next.view).webViewClient.shouldInterceptRequest(next.view, request("https://cdn.example/chapter2"))
        pump { first.isCompleted && queued.isCompleted }
        runBlocking { first.await(); queued.await() }
        assertEquals(listOf(1, 1), created.map { it.closes })
    }

    @Test fun profilePauseRevokesCaptureBeforeAnyLatePublication() {
        answer = null
        val operation = start(InterceptionConfig(8000, 1, filterScript = "return true;"))
        val browser = browser(); val client = shadowOf(browser.view).webViewClient
        client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter"))
        pump { browser.callbacks.isNotEmpty() }
        storage.pause(); profile = "other-viewer"
        browser.callbacks.single().onReceiveValue("true")
        pump { operation.isCompleted }
        assertTrue(operation.isCancelled)
        assertNotNull(client.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter")))
        storage.resume()
        storage.open(profile, "a".repeat(64)).use { other ->
            assertTrue(other.getSharedPreferences("source-fixture", Context.MODE_PRIVATE).all.isEmpty())
        }
    }

    @Test fun invalidInputsAndExhaustedBudgetDoNotAllocateABrowser() = runBlocking<Unit> {
        for (config in listOf(InterceptionConfig(0), InterceptionConfig(60_001), InterceptionConfig(8000, 201),
            InterceptionConfig(8000, pageScript = "x".repeat(1024 * 1024 + 1)))) {
            assertTrue(runCatching { capture.capture("https://books.example/page", Headers.Builder().build(), config) }.isFailure)
        }
        assertTrue(runCatching { capture.capture("http://localhost/private", Headers.Builder().build(), InterceptionConfig(8000)) }.isFailure)
        assertTrue(runCatching { withSourceOperationTimeout(1000) {
            capture.capture("https://books.example/page", Headers.Builder().build(), InterceptionConfig(8000))
        } }.isFailure)
        assertTrue(created.isEmpty())
    }

    @Test fun captureTimeoutReturnsAnEmptySnapshotAfterClosingItsBrowser() {
        val operation = start(InterceptionConfig(1))
        pump { operation.isCompleted }
        assertTrue(runBlocking { operation.await() }.isEmpty()); assertEquals(1, created.size)
        assertEquals(1, created.single().closes)
    }

    @Test fun nonBooleanPredicateFailsAndClosesRatherThanAcceptingARequest() {
        answer = "\"true\""
        val operation = start(InterceptionConfig(8000, 1, filterScript = "return 'true';"))
        val browser = browser()
        shadowOf(browser.view).webViewClient.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter"))
        pump { operation.isCompleted }
        assertTrue(runBlocking { runCatching { operation.await() }.isFailure })
        assertEquals(1, browser.closes)
    }

    @Test fun aPredicateCallbackTimeoutIsAFailureRatherThanAnEmptySuccessfulCapture() {
        answer = null
        val operation = start(InterceptionConfig(8000, 1, filterScript = "return true;"))
        val browser = browser()
        shadowOf(browser.view).webViewClient.shouldInterceptRequest(browser.view, request("https://cdn.example/chapter"))
        pump { browser.callbacks.isNotEmpty() }
        pump { operation.isCompleted }
        assertTrue(runBlocking { runCatching { operation.await() }.isFailure })
        assertEquals(1, browser.closes)
    }

    @Test fun sourceTlsFailureRejectsTheCertificateAndClosesTheCapture() {
        val operation = start(); val browser = browser()
        val handler = org.robolectric.util.ReflectionHelpers.newInstance(android.webkit.SslErrorHandler::class.java)
        shadowOf(browser.view).webViewClient.onReceivedSslError(browser.view, handler, null)
        pump { operation.isCompleted }
        assertTrue(runBlocking { runCatching { operation.await() }.isFailure })
        val shadow = org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowSslErrorHandler>(handler)
        assertTrue(shadow.wasCancelCalled()); assertFalse(shadow.wasProceedCalled())
        assertEquals(1, browser.closes)
    }

    @Test fun supportedRendererFailureFinishesAndDisposesOnlyThisCapture() {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val operation = start(); val browser = browser()
        val detail = object : android.webkit.RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_BOUND
        }
        assertTrue(shadowOf(browser.view).webViewClient.onRenderProcessGone(browser.view, detail))
        pump { operation.isCompleted }
        assertTrue(runBlocking { runCatching { operation.await() }.isFailure }); assertEquals(1, browser.closes)
    }

    @Test fun actualCompiledCatalogueControllerUsesTheBoundParserHeadersAndCaptureHost() {
        val inventory = KotatsuBundledInventory.decode(File("src/main/assets/extensions/kotatsu-sources.json").readBytes())
        val source = inventory.sources.first { !it.broken && it.locale == "en" && it.contentType == "MANGA" }
        val decisions = MutableStateFlow(CompiledSourceChoices())
        val database = MediaDatabase(application, "browser-capture-controller.db")
        var capturedUrl: String? = null
        val runtime = CompiledSourceRuntime(storage, { inventory }, { decisions.value }, { profile }, true,
            userAgent = { "Fallback UA" }, parserFactory = { context, actual ->
                KotatsuCatalogTest.Api(actual).also { api ->
                    api.headers = Headers.Builder().add("User-Agent", "Bound parser UA").build()
                    api.getListOverride = { _, _, _ ->
                        capturedUrl = context.interceptWebViewRequests("https://books.example/page", InterceptionConfig(8000, 1)).single().url
                        api.rows
                    }
                }
            }, browserFactory = { original -> owner.close(); owner = original; factory })
        val controller = SourceSessionController(ExtensionRepositoryRegistry(database), true, 8, 35, "arm64-v8a", { profile },
            { true }, { error("No signed settings") }, decisions, MutableStateFlow(false),
            { error("No signed bootstrap") }, compiledRuntime = runtime)
        try {
            val call = scope.async { SourceCatalogRepository(controller).search(source.ownerKey, "browser-fixture", "query", 1) }
            val browser = browser()
            assertEquals("Bound parser UA", browser.view.settings.userAgentString)
            shadowOf(browser.view).webViewClient.shouldInterceptRequest(browser.view, request("https://cdn.example/canonical"))
            pump { call.isCompleted }
            val result = runBlocking { call.await() }
            assertEquals("https://cdn.example/canonical", capturedUrl)
            assertEquals("kotatsu", result.items.single().ref.sourceRef!!.engine)
            assertEquals(profile, result.items.single().profileId)
            assertEquals(1, browser.closes)
        } finally {
            val drain = scope.async { controller.close() }; pump { drain.isCompleted }; runBlocking { drain.await() }
            database.close(); application.deleteDatabase("browser-capture-controller.db")
        }
    }
}

package cc.anilife.runtime

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Looper
import android.webkit.*
import com.lagradost.api.ctx
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.DataStore
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSslErrorHandler
import org.robolectric.shadows.ShadowWebView
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class, shadows = [TrackingWebView::class])
@LooperMode(LooperMode.Mode.PAUSED)
class WebViewResolverLifecycleTest {
    private lateinit var scope: CoroutineScope
    private val request = Request.Builder().url("https://resolver.invalid/page").build()

    @Before fun setup() {
        TrackingWebView.created.clear()
        ctx = WeakReference(RuntimeEnvironment.getApplication())
        WebViewResolver.webViewUserAgent = null
        RuntimeLogSink.sink = null
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After fun cleanup() {
        scope.cancel()
        pump { scope.coroutineContext[Job]!!.isCompleted }
        TrackingWebView.created.filterNot { shadowOf(it).wasDestroyCalled() }.forEach { it.destroy() }
        TrackingWebView.created.clear()
        ctx = null
        RuntimeLogSink.sink = null
    }

    private fun resolver(timeout: Long = 60_000) = WebViewResolver(Regex("/video\\.m3u8"),
        listOf(Regex("/subtitle\\.vtt")), null, false, null, null, timeout)

    private fun start(timeout: Long = 60_000, callback: (Request) -> Boolean = { false }) = scope.async {
        resolver(timeout).resolveUsingWebView(request, callback)
    }

    private fun pump(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail("resolver did not reach the expected lifecycle state")
    }

    private fun view(): WebView {
        pump { TrackingWebView.created.any { shadowOf(it).webViewClient != null } }
        return TrackingWebView.created.single()
    }

    @Test fun `default user agent lookup does not allocate a resolver WebView`() {
        val agent = WebViewResolver.getWebViewUserAgent()
        assertNotNull(agent)
        assertEquals(agent, WebViewResolver.getWebViewUserAgent())
        assertTrue(TrackingWebView.created.isEmpty())
    }

    @Test fun `cancellation destroys the owned WebView before completion and suppresses late callbacks`() {
        var callbacks = 0
        val operation = start { callbacks++; false }
        val view = view()
        val client = shadowOf(view).webViewClient
        operation.cancel()
        pump { operation.isCompleted }
        assertTrue(operation.isCancelled)
        assertTrue(shadowOf(view).wasDestroyCalled())
        client.shouldInterceptRequest(view, fakeRequest("https://cdn.invalid/video.m3u8"))
        assertEquals(0, callbacks)
    }

    @Test fun `timeout releases the WebView`() {
        val operation = start(timeout = 0)
        pump { operation.isCompleted }
        assertNull(runBlocking { operation.await() }.first)
        assertTrue(shadowOf(TrackingWebView.created.single()).wasDestroyCalled())
    }

    @Test fun `TLS failure cancels rather than proceeds and finishes resolution`() {
        val operation = start()
        val view = view()
        val handler = ReflectionHelpers.newInstance(SslErrorHandler::class.java)
        // Certificate parsing is separate from this callback's unconditional rejection policy.
        shadowOf(view).webViewClient.onReceivedSslError(view, handler, null)
        pump { operation.isCompleted }
        val handlerShadow = Shadow.extract<ShadowSslErrorHandler>(handler)
        assertTrue(handlerShadow.wasCancelCalled())
        assertFalse(handlerShadow.wasProceedCalled())
        assertNull(runBlocking { operation.await() }.first)
        assertTrue(shadowOf(view).wasDestroyCalled())
    }

    @Test fun `successful resolution retains the request and a stable extra request snapshot`() {
        val seen = mutableListOf<String>()
        val operation = start { seen += it.url.toString(); false }
        val view = view()
        val client = shadowOf(view).webViewClient
        client.shouldInterceptRequest(view, fakeRequest("https://cdn.invalid/subtitle.vtt"))
        val media = "https://cdn.invalid/video.m3u8?token=fixture"
        client.shouldInterceptRequest(view, fakeRequest(media))
        pump { operation.isCompleted }
        val result = runBlocking { operation.await() }
        assertEquals(media, result.first!!.url.toString())
        assertEquals(listOf("https://cdn.invalid/subtitle.vtt"), result.second.map { it.url.toString() })
        assertTrue(shadowOf(view).wasDestroyCalled())
        client.shouldInterceptRequest(view, fakeRequest("https://cdn.invalid/subtitle.vtt?late=true"))
        assertEquals(1, result.second.size)
        assertEquals(2, seen.size)
    }

    @Test fun `Chromium callbacks retain the original SDK owner rather than unbound defaults`() {
        val source = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences("resolver_owned_$name", mode)
        }
        var callbacks = 0
        var released = 0
        val network = okhttp3.OkHttpClient()
        val browser = PluginBrowserFactory { context, initial ->
            assertSame(source, context); assertEquals(request.url, initial.url)
            object : PluginBrowserSession {
                override val view = WebView(context)
                override suspend fun beforeRequest(request: Request, relevant: Boolean) { assertSame(source, CloudStreamApp.getContext()) }
                override suspend fun close() { view.destroy(); released++ }
            }
        }
        val operation = scope.async {
            CloudStreamApp.withPluginBrowserNetwork(source, network, browser) {
                val requests = app
                resolver().resolveUsingWebView(request) {
                    assertSame(source, CloudStreamApp.getContext())
                    assertSame(source, com.lagradost.api.getContext())
                    assertSame(requests, app)
                    CloudStreamApp.setKey("resolver-callback", "owned")
                    callbacks++; false
                }
            }
        }
        val ownedView = view()
        assertSame(source, ownedView.context)
        val client = shadowOf(ownedView).webViewClient
        client.shouldInterceptRequest(ownedView, fakeRequest("https://cdn.invalid/video.m3u8"))
        pump { operation.isCompleted }
        assertEquals("https://cdn.invalid/video.m3u8", runBlocking { operation.await() }.first!!.url.toString())
        assertEquals(1, callbacks)
        assertEquals(1, released)
        assertTrue(DataStore.getSharedPrefs(source).contains("resolver-callback"))
        client.shouldInterceptRequest(ownedView, fakeRequest("https://cdn.invalid/video.m3u8?late=true"))
        assertEquals(1, callbacks)
        network.dispatcher.cancelAll(); network.connectionPool.evictAll()
    }

    @Test fun `an owned SDK resolver cannot silently fall back to the application browser jar`() {
        val source = RuntimeEnvironment.getApplication()
        val operation = scope.async {
            CloudStreamApp.withPluginContext(source) { resolver(timeout = 0).resolveUsingWebView(request) { false } }
        }
        pump { operation.isCompleted }
        assertNull(runBlocking { operation.await() }.first)
        assertTrue(TrackingWebView.created.isEmpty())
    }

    @Test fun `scope retirement awaits an escaped browser close and rejects its late requests`() {
        val source = RuntimeEnvironment.getApplication()
        val enteredClose = CompletableDeferred<Unit>(); val releaseClose = CompletableDeferred<Unit>()
        val network = okhttp3.OkHttpClient()
        lateinit var escaped: PluginBrowserSession
        val browser = PluginBrowserFactory { context, _ -> object : PluginBrowserSession {
            override val view = WebView(context)
            override suspend fun close() { enteredClose.complete(Unit); releaseClose.await(); view.destroy() }
        } }
        val operation = scope.async {
            CloudStreamApp.withPluginBrowserNetwork(source, network, browser) {
                withContext(Dispatchers.Main) { escaped = CloudStreamApp.createPluginBrowser(source, request) }
            }
        }
        try {
            pump { enteredClose.isCompleted }
            assertFalse(operation.isCompleted)
            assertTrue(runBlocking { runCatching { escaped.beforeRequest(request, true) }.isFailure })
            releaseClose.complete(Unit)
            pump { operation.isCompleted }
            runBlocking { operation.await() }
            assertTrue(shadowOf(escaped.view).wasDestroyCalled())
        } finally { releaseClose.complete(Unit); network.dispatcher.cancelAll(); network.connectionPool.evictAll() }
    }

    @Test fun `scope retirement cancels and awaits a detached browser still opening`() {
        val source = RuntimeEnvironment.getApplication()
        val entered = CompletableDeferred<Unit>()
        val detached = SupervisorJob()
        val network = okhttp3.OkHttpClient()
        val pending = java.util.concurrent.atomic.AtomicReference<Deferred<PluginBrowserSession>>()
        val created = CopyOnWriteArrayList<WebView>()
        val browser = PluginBrowserFactory { context, _ ->
            val view = WebView(context).also { created += it }
            try { entered.complete(Unit); awaitCancellation() }
            finally { view.destroy() }
        }
        val operation = scope.async {
            CloudStreamApp.withPluginBrowserNetwork(source, network, browser) {
                pending.set(CoroutineScope(currentCoroutineContext() + detached).async {
                    withContext(Dispatchers.Main) { CloudStreamApp.createPluginBrowser(source, request) }
                })
                entered.await()
            }
        }
        try {
            pump { operation.isCompleted && pending.get()?.isCompleted == true }
            runBlocking { operation.await() }
            assertTrue(requireNotNull(pending.get()).isCancelled)
            assertEquals(1, created.size)
            assertTrue(created.all { shadowOf(it).wasDestroyCalled() })
        } finally { detached.cancel(); network.dispatcher.cancelAll(); network.connectionPool.evictAll() }
    }

    @Test fun `cancelling before main creation leaves no detached WebView`() {
        val operation = start()
        operation.cancel()
        pump { operation.isCompleted }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(TrackingWebView.created.isEmpty())
    }

    @Test fun `callback failure still ends resolution and destroys the WebView`() {
        val operation = start { throw IllegalArgumentException("fixture callback failed") }
        val view = view()
        assertThrows(IllegalArgumentException::class.java) {
            shadowOf(view).webViewClient.shouldInterceptRequest(view, fakeRequest("https://cdn.invalid/video.m3u8"))
        }
        pump { operation.isCompleted }
        assertNull(runBlocking { operation.await() }.first)
        assertTrue(shadowOf(view).wasDestroyCalled())
    }

    @Suppress("DEPRECATION")
    @Test fun `API22 main frame network error finishes without waiting for the timeout`() {
        val operation = start()
        val view = view()
        shadowOf(view).webViewClient.onReceivedError(view, WebViewClient.ERROR_CONNECT, "fixture error", request.url.toString())
        pump { operation.isCompleted }
        assertNull(runBlocking { operation.await() }.first)
        assertTrue(shadowOf(view).wasDestroyCalled())
    }

    private fun fakeRequest(value: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(value)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }
}

@Implements(WebView::class)
class TrackingWebView : ShadowWebView() {
    @RealObject private lateinit var actual: WebView

    @Implementation override fun getSettings(): WebSettings {
        created.addIfAbsent(actual)
        return super.getSettings()
    }

    companion object { val created = CopyOnWriteArrayList<WebView>() }
}

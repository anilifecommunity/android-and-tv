package cc.anilife.runtime

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.webkit.*
import com.lagradost.api.ctx
import com.lagradost.cloudstream3.network.WebViewResolver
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

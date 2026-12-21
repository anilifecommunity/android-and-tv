package com.anilili.data.extensions

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.io.Closeable
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.*
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig

/** Managed WebView capture reuses actual private browser/profile/cookie ownership. No app bridge. */
internal class SourceBrowserCapture(private val owner: NativeSourcePreferences.NativePreferenceContext,
    private val factory: PluginBrowserFactory, private val userAgent: String, private val verify: () -> Unit) : Closeable {
    private val lock = Any()
    private val serial = Mutex()
    @Volatile private var closed = false
    private val operations = mutableSetOf<Operation>()
    private class Operation(val job: Job) {
        @Volatile var browser: PluginBrowserSession? = null
        @Volatile var active = true
        val done = CompletableDeferred<Unit>()
    }
    init { owner.onClose(this) }
    private fun current(operation: Operation) {
        check(!closed && operation.active); owner.requireCurrent(); verify()
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun capture(url: String, headers: Headers, config: InterceptionConfig): List<InterceptedRequest> = coroutineScope {
        val address = url.toHttpUrl().also(::requireSourceUrl)
        require(headers.size <= 128 && headers.sumOf { (it.first + it.second).toByteArray(Charsets.UTF_8).size.toLong() } <= 32768)
        require(config.timeoutMs in 1L..60_000L && config.maxRequests in 1..200)
        val captureDeadline = System.nanoTime() + config.timeoutMs * 1_000_000L
        val agent = (headers["User-Agent"] ?: userAgent).also {
            require(it.length in 1..4096 && Charsets.UTF_8.newEncoder().canEncode(it) && it.none { c -> c < ' ' || c == '\u007f' })
        }
        listOfNotNull(config.filterScript, config.pageScript).forEach {
            require(it.toByteArray(Charsets.UTF_8).size <= 1024 * 1024 && Charsets.UTF_8.newEncoder().canEncode(it))
        }
        val budget = currentCoroutineContext()[SourceOperationBudget]
        check(budget == null || budget.remainingMillis() > 5000) { "Source browser has no remaining request budget" }
        val operation = Operation(currentCoroutineContext().job)
        synchronized(lock) { check(!closed); require(operations.size < 4); operations.add(operation) }
        var locked = false
        try {
            serial.lock(); locked = true
            current(operation)
            val events = Channel<InterceptedRequest>(256)
            val result = mutableListOf<InterceptedRequest>()
            var capturedBytes = 0L
            val finished = CompletableDeferred<Unit>()
            val callbacks = currentCoroutineContext().minusKey(ContinuationInterceptor)
            val request = Request.Builder().url(address).headers(headers).get().build()
            var collector: Job? = null
            try {
                withContext(Dispatchers.Main.immediate) {
                    current(operation)
                    // Publish before dispatcher return: cancellation after creation still owns it.
                    val browser = factory.open(owner, request).also { operation.browser = it }
                    current(operation)
                    val view = browser.view
                    view.settings.javaScriptEnabled = true; view.settings.domStorageEnabled = true
                    view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    view.settings.userAgentString = agent
                    view.webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
                    }
                    open class OwnedClient : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView, incoming: WebResourceRequest): WebResourceResponse? = try {
                            runBlocking(callbacks) {
                                current(operation)
                                val captured = record(incoming)
                                // Cookie ownership uses URL scope, not a fabricated POST body.
                                browser.beforeRequest(cookieRequest(captured), relevant = false)
                                if (config.urlPattern?.containsMatchIn(captured.url) != false) {
                                    if (!events.trySend(captured).isSuccess) finished.completeExceptionally(IllegalStateException("Source browser request limit"))
                                }
                                null
                            }
                        } catch (_: CancellationException) { blocked() }
                        catch (_: Exception) { blocked() }
                        override fun shouldOverrideUrlLoading(view: WebView, next: WebResourceRequest) = !allowed(operation, next.url)
                        @Deprecated("Deprecated in Android")
                        override fun shouldOverrideUrlLoading(view: WebView, next: String) = !allowed(operation, Uri.parse(next))
                        override fun onPageFinished(view: WebView, page: String) {
                            config.pageScript?.let { script ->
                                if (allowed(operation, Uri.parse(page))) view.evaluateJavascript(script, null)
                            }
                        }
                        override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError?) {
                            handler.cancel()
                            finished.completeExceptionally(IllegalStateException("Source browser secure connection failed"))
                        }
                    }
                    @android.annotation.TargetApi(26)
                    class ModernClient : OwnedClient() {
                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                            finished.completeExceptionally(IllegalStateException("Source browser renderer ended"))
                            return true
                        }
                    }
                    view.webViewClient = if (android.os.Build.VERSION.SDK_INT >= 26) ModernClient() else OwnedClient()
                }
                val browser = requireNotNull(operation.browser)
                collector = launch {
                    try { for (captured in events) {
                        current(operation)
                        val accepted = config.filterScript?.let { predicate(browser.view, captured, it, operation) } ?: true
                        if (accepted) {
                            browser.beforeRequest(cookieRequest(captured), relevant = true)
                            current(operation)
                            capturedBytes += captured.url.toByteArray(Charsets.UTF_8).size + captured.headers.entries.sumOf {
                                (it.key + it.value).toByteArray(Charsets.UTF_8).size.toLong()
                            }
                            require(capturedBytes <= 1024 * 1024) { "Source browser capture byte limit" }
                            result += captured
                            if (result.size >= config.maxRequests) { finished.complete(Unit); break }
                        }
                    } } catch (failure: Throwable) {
                        if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
                        finished.completeExceptionally(failure)
                    }
                }
                withContext(Dispatchers.Main.immediate) { current(operation); browser.view.loadUrl(address.toString(), headers.toMap()) }
                val window = minOf(((captureDeadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(0),
                    budget?.remainingMillis()?.minus(5000)?.coerceAtLeast(0) ?: config.timeoutMs)
                withTimeoutOrNull(window) { finished.await() }
                current(operation)
                // The event worker owns the mutable list. Join it before taking the result.
                operation.active = false; events.close(); collector?.cancelAndJoin()
                owner.requireCurrent(); verify(); currentCoroutineContext().ensureActive()
                result.toList()
            } finally { withContext(NonCancellable) {
                operation.active = false; events.close(); collector?.cancelAndJoin()
            } }
        } finally { withContext(NonCancellable) {
            operation.active = false
            try { operation.browser?.close() }
            finally {
                synchronized(lock) { operations.remove(operation) }
                if (locked) serial.unlock()
                operation.done.complete(Unit)
            }
        } }
    }

    private fun allowed(operation: Operation, uri: Uri): Boolean = runCatching {
        current(operation); requireSourceUrl(uri.toString().toHttpUrl())
    }.isSuccess
    private fun blocked() = WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(byteArrayOf()))
    private fun cookieRequest(request: InterceptedRequest) = Request.Builder().url(request.url).get().build()
    private fun record(request: WebResourceRequest): InterceptedRequest {
        val url = request.url.toString().toHttpUrl().also(::requireSourceUrl)
        val method = request.method.also { require(it.matches(Regex("[A-Z][A-Z0-9-]{0,15}"))) }
        val headers = request.requestHeaders.toMap()
        require(headers.size <= 128 && headers.entries.sumOf { (it.key + it.value).toByteArray(Charsets.UTF_8).size.toLong() } <= 32768)
        Headers.Builder().apply { headers.forEach { (key, value) -> add(key, value) } }.build()
        return InterceptedRequest(url.toString(), method, headers, System.currentTimeMillis(), null)
    }
    private suspend fun predicate(view: WebView, request: InterceptedRequest, script: String, operation: Operation): Boolean {
        val data = buildJsonObject {
            put("url", request.url); put("method", request.method); put("timestamp", request.timestamp); put("body", JsonNull)
            put("headers", buildJsonObject { request.headers.forEach { (key, value) -> put(key, value) } })
        }
        // Only the intentionally supplied source function is code; intercepted values are JSON.
        val expression = "(function(request){\n$script\n})($data)"
        return withTimeout(2000) { withContext(Dispatchers.Main.immediate) {
            current(operation)
            suspendCancellableCoroutine { continuation ->
                view.evaluateJavascript(expression) { value ->
                    if (continuation.isActive) try {
                        current(operation)
                        require(value == "true" || value == "false") { "Source browser predicate must return a boolean" }
                        continuation.resume(value == "true")
                    } catch (failure: Throwable) { continuation.resumeWithException(failure) }
                }
            }
        } }
    }
    override fun close() {
        val active = synchronized(lock) { closed = true; operations.toList() }
        active.forEach { it.active = false; it.job.cancel(SourceWorkCancelled()) }
    }
    suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        close(); synchronized(lock) { operations.toList() }.forEach { it.done.await() }; owner.release(this@SourceBrowserCapture)
    }
    override fun toString() = "OwnedSourceBrowserCapture"
}

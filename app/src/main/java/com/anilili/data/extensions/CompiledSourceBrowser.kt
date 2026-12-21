package com.anilili.data.extensions

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslError
import android.view.ViewGroup
import android.webkit.*
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.io.Closeable
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class CompiledBrowserState(val ready: Boolean = false, val closed: Boolean = false, val message: String? = null)

/** A human-owned source website, never a parser or an application/tracker account browser. */
internal class CompiledSourceBrowserVisit(private val installed: CompiledInstalledSource,
    private val owner: NativeSourcePreferences.NativePreferenceContext, private val factory: PluginBrowserFactory,
    private val request: Request, private val userAgent: String, private val release: suspend () -> Unit) : Closeable {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val finished = CompletableDeferred<Unit>()
    private val stamp = owner.stamp()
    @Volatile private var closed = false
    @Volatile private var browser: PluginBrowserSession? = null
    private var started = false
    private var verify: (suspend () -> Unit)? = null
    private var removed: () -> Unit = {}
    private val _state = MutableStateFlow(CompiledBrowserState())
    val state = _state.asStateFlow()
    val profileId get() = installed.profileId
    val ownerKey get() = installed.source.ownerKey
    val name get() = installed.source.name
    val host get() = request.url.host
    val view get() = requireNotNull(browser).view
    init {
        requireSourceUrl(request.url); owner.requireStamp(stamp)
        require(stamp.profileId == installed.profileId && stamp.packageKey == installed.source.ownerKey &&
            stamp.configurationRevision == installed.configurationRevision)
        require(request.method == "GET" && request.body == null && request.headers.size <= 128 &&
            request.headers.sumOf { (it.first + it.second).toByteArray(Charsets.UTF_8).size.toLong() } <= 32768)
        require(userAgent.length in 1..4096 && Charsets.UTF_8.newEncoder().canEncode(userAgent) && userAgent.none { it < ' ' || it == '\u007f' })
        owner.onClose(this)
    }

    fun belongsTo(actual: CompiledInstalledSource) = installed.authoritySha256 == actual.authoritySha256 &&
        installed.configurationRevision == actual.configurationRevision && installed.installation == actual.installation

    /** Registration and callback publication are atomic with respect to revocation. */
    fun admit(validate: suspend () -> Unit, register: () -> Unit, onRemoved: () -> Unit) = synchronized(lock) {
        check(!closed && !started && verify == null)
        register(); verify = validate; removed = onRemoved
    }
    suspend fun validate() {
        check(!closed); owner.requireStamp(stamp)
        requireNotNull(verify) { "Source browser has not been admitted" }.invoke()
        owner.requireStamp(stamp); check(!closed); currentCoroutineContext().ensureActive()
    }
    private fun allowed(uri: Uri) = runCatching {
        check(!closed); owner.requireStamp(stamp); requireSourceUrl(uri.toString().toHttpUrl())
    }.isSuccess

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun open() {
        val opening = synchronized(lock) {
            check(!closed && !started && verify != null); started = true
            scope.async(start = CoroutineStart.LAZY) {
                validate()
                // Assign on Main before any dispatcher handoff can lose the created session.
                val owned = factory.open(owner, request).also { browser = it }
                validate()
                val view = owned.view
                view.settings.javaScriptEnabled = true; view.settings.domStorageEnabled = true
                view.settings.allowFileAccess = false; view.settings.allowContentAccess = false
                view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                view.settings.setSupportMultipleWindows(false); view.settings.userAgentString = userAgent
                view.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
                }
                val callbacks = scope.coroutineContext.minusKey(ContinuationInterceptor)
                open class OwnedClient : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, next: WebResourceRequest) = !allowed(next.url)
                    @Deprecated("Deprecated in Android")
                    override fun shouldOverrideUrlLoading(view: WebView, next: String) = !allowed(Uri.parse(next))
                    override fun shouldInterceptRequest(view: WebView, next: WebResourceRequest): WebResourceResponse? = try {
                        runBlocking(callbacks) {
                            validate()
                            val url = next.url.toString().toHttpUrl().also(::requireSourceUrl)
                            owned.beforeRequest(Request.Builder().url(url).get().build(), next.isForMainFrame)
                            validate(); null
                        }
                    } catch (_: Exception) { WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(byteArrayOf())) }
                    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) {
                        handler.cancel()
                        if (!closed) _state.value = _state.value.copy(message = "The source website's secure connection could not be verified.")
                    }
                    @Deprecated("Deprecated in Android")
                    override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                        if (!closed)
                            _state.value = _state.value.copy(message = "The source website could not be loaded. Close it and try again.")
                    }
                }
                @android.annotation.TargetApi(26)
                class ModernClient : OwnedClient() {
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        _state.value = _state.value.copy(message = "The source website stopped responding. Close it and try again.")
                        this@CompiledSourceBrowserVisit.close()
                        return true
                    }
                }
                view.webViewClient = if (android.os.Build.VERSION.SDK_INT >= 26) ModernClient() else OwnedClient()
                validate(); view.loadUrl(request.url.toString(), request.headers.toMap())
                _state.value = CompiledBrowserState(ready = true)
            }
        }
        try {
            opening.start(); opening.await()
            scope.launch {
                val deadline = System.nanoTime() + 600_000_000_000L
                try {
                    while (true) {
                        delay(1000); validate()
                        check(System.nanoTime() < deadline) { "Source browser expired" }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { close() }
            }
        } catch (failure: Throwable) {
            try { closeAndJoin() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true; _state.value = _state.value.copy(ready = false, closed = true)
        }
        scope.cancel(SourceWorkCancelled())
        // Cleanup is deliberately outside the cancelled UI/browser scope and joins all its work.
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        cleanup.launch {
            var failure: Throwable? = null
            try {
                scope.coroutineContext.job.join()
                browser?.let { owned ->
                    try { withContext(Dispatchers.Main.immediate) { (owned.view.parent as? ViewGroup)?.removeView(owned.view) } }
                    finally { owned.close() }
                }
            } catch (error: Throwable) { failure = error }
            finally {
                try { owner.release(this@CompiledSourceBrowserVisit); owner.close() } catch (error: Throwable) { failure = error }
                try { release() } catch (error: Throwable) { failure = error }
                try { removed() } catch (error: Throwable) { failure = error }
                if (failure == null) finished.complete(Unit) else {
                    _state.value = _state.value.copy(message = "The source session could not be confirmed. Retry the source after closing this page.")
                    finished.completeExceptionally(requireNotNull(failure))
                }
                cleanup.cancel()
            }
        }
    }
    suspend fun closeAndJoin(): Unit = withContext(NonCancellable) { close(); finished.await() }
    override fun toString() = "CompiledSourceBrowserVisit"
}

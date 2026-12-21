package com.anilili.data.extensions

import android.util.Base64
import com.lagradost.cloudstream3.PluginBrowserFactory
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import okhttp3.Headers
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.webview.InterceptedRequest
import org.koitharu.kotatsu.parsers.webview.InterceptionConfig

internal enum class KotatsuBrowserPurpose { ACTION, REQUEST_CAPTURE }
internal class KotatsuBrowserRequired(val originalSource: String, val privateUrl: HttpUrl, val purpose: KotatsuBrowserPurpose) :
    IllegalStateException("This source needs an available private browser interaction")

/** One original source/configuration lease. Admission and installed/default state stay in the controller. */
internal class KotatsuLoaderContext(private val owner: NativeSourcePreferences.NativePreferenceContext,
    private val source: ParserMangaSource, private val bundle: ParsersBundle,
    private val defaultUserAgent: String, conservativeMemory: Boolean,
    private val browserFactory: PluginBrowserFactory? = null) : MangaLoaderContext(), Closeable {
    private val closed = AtomicBoolean(false)
    private val stamp = owner.stamp().also {
        require(owner.belongsTo(KotatsuSourceMetadata(source).ownerKey) && bundle.apiVersion == 1)
        require(defaultUserAgent.length in 1..1024 && Charsets.UTF_8.newEncoder().canEncode(defaultUserAgent)
            && defaultUserAgent.none { c -> c < ' ' || c == '\u007f' })
        require(bundle.findSource(source.name)?.name == source.name)
    }
    override val parsers: ParsersBundle = object : ParsersBundle by bundle {
        override val sources = listOf(source)
        override fun findSource(name: String) = source.takeIf { it.name == name }
        override fun newParser(source: ParserMangaSource, context: MangaLoaderContext): MangaParser {
            requireCurrent(); require(context === this@KotatsuLoaderContext && source.name == this@KotatsuLoaderContext.source.name)
            return bundle.newParser(source, context).also { requireCurrent() }
        }
        override suspend fun resolveLink(context: MangaLoaderContext, link: HttpUrl): Manga? {
            requireCurrent(); require(context === this@KotatsuLoaderContext); requireSourceUrl(link)
            // This upstream resolver constructs candidates from the entire static enum, bypassing
            // ParsersBundle.sources. Shared links need a separate source-picker admission flow.
            return null
        }
    }
    private val configuration = KotatsuSourceConfig(owner, source.name, ::requireCurrent)
    private val network = NativeSourceNetwork(owner, maxBodyBytes = MAX_SOURCE_IMAGE_BYTES.toLong())
    private val scripts = SourceScriptEvaluator(::requireCurrent)
    private val bitmaps = KotatsuBitmapResources(owner, if (conservativeMemory) 2_000_000L else 4_000_000L)
    @Volatile private var parser: MangaParser? = null
    private val browserHolder = lazy { SourceBrowserCapture(owner, requireNotNull(browserFactory), defaultUserAgent, ::requireCurrent) }
    init { owner.onClose(this) }

    fun requireCurrent() { check(!closed.get()) { "Comics source context ended" }; owner.requireStamp(stamp) }
    fun bindParser(parser: MangaParser) {
        requireCurrent(); check(this.parser == null && parser.source.name == source.name); this.parser = parser
    }
    override val httpClient get() = network.client.also { requireCurrent() }
    override val cookieJar get() = httpClient.cookieJar
    override fun getDefaultUserAgent() = defaultUserAgent.also { requireCurrent() }
    override fun getConfig(source: MangaSource) = configuration.also {
        requireCurrent(); require(source.name == this.source.name) { "Comics settings belong to another source" }
    }

    override fun encodeBase64(data: ByteArray): String {
        requireCurrent(); require(data.size <= 1024 * 1024)
        return Base64.encodeToString(data, Base64.NO_WRAP).also { requireCurrent() }
    }
    override fun decodeBase64(data: String): ByteArray {
        requireCurrent(); require(data.length <= 2 * 1024 * 1024)
        return Base64.decode(data, Base64.DEFAULT).also { require(it.size <= 1024 * 1024); requireCurrent() }
    }

    @Deprecated("Provide a base url")
    override suspend fun evaluateJs(script: String): String? = evaluateJs("", script, 10_000)
    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? {
        requireCurrent(); require(timeout in 1L..60_000L)
        val location = baseUrl.takeIf { it.isNotEmpty() }?.toHttpUrl()?.also(::requireSourceUrl)
        // Pure evaluation supplies location/UA, never a DOM, cookie access or an account HTTP client.
        val bindings = buildString {
            append("globalThis.window = globalThis; globalThis.navigator = Object.freeze({userAgent:")
            append(JsonPrimitive(defaultUserAgent)); append("});\n")
            if (location != null) {
                append("globalThis.location = Object.freeze("); append(buildJsonObject {
                    put("href", location.toString()); put("protocol", location.scheme + ":"); put("host", location.host + if (location.port == 443) "" else ":${location.port}")
                    put("hostname", location.host); put("port", if (location.port == 443) "" else location.port.toString())
                    put("origin", location.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/"))
                    put("pathname", location.encodedPath); put("search", location.encodedQuery?.let { "?$it" }.orEmpty())
                    put("hash", location.encodedFragment?.let { "#$it" }.orEmpty())
                }); append(");\n")
            }
        }
        return scripts.evaluate(bindings + script, timeout.toInt()).also { requireCurrent() }
    }

    private fun browser(url: String, purpose: KotatsuBrowserPurpose): Nothing {
        requireCurrent()
        val address = url.toHttpUrl().also(::requireSourceUrl)
        throw KotatsuBrowserRequired(source.name, address, purpose)
    }
    override fun requestBrowserAction(parser: MangaParser, url: String): Nothing {
        require(parser.source.name == source.name)
        browser(url, KotatsuBrowserPurpose.ACTION)
    }
    override suspend fun interceptWebViewRequests(url: String, interceptorScript: String, timeout: Long): List<InterceptedRequest> =
        interceptWebViewRequests(url, InterceptionConfig(timeoutMs = timeout, filterScript = interceptorScript))
    override suspend fun interceptWebViewRequests(url: String, config: InterceptionConfig): List<InterceptedRequest> {
        requireCurrent()
        if (browserFactory == null) browser(url, KotatsuBrowserPurpose.REQUEST_CAPTURE)
        val headers = parser?.getRequestHeaders() ?: Headers.Builder().add("User-Agent", defaultUserAgent).build()
        return browserHolder.value.capture(url, headers, config).also { requireCurrent() }
    }
    override suspend fun captureWebViewUrls(pageUrl: String, urlPattern: Regex, timeout: Long): List<String> =
        interceptWebViewRequests(pageUrl, InterceptionConfig(timeoutMs = timeout, urlPattern = urlPattern)).map { it.url }

    override fun createBitmap(width: Int, height: Int): Bitmap {
        requireCurrent(); return bitmaps.create(width, height).also { requireCurrent() }
    }
    override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response {
        try { requireCurrent() } catch (failure: Throwable) { response.close(); throw failure }
        return bitmaps.redraw(response, redraw).also { result ->
            try { requireCurrent() } catch (failure: Throwable) { result.close(); throw failure }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        parser = null
        try { network.close() } finally {
            try { bitmaps.close() } finally {
                try { scripts.close() } finally { try { if (browserHolder.isInitialized()) browserHolder.value.close() } finally { owner.release(this) } }
            }
        }
    }
    suspend fun closeAndJoin() {
        try { close() } finally { try { scripts.closeAndJoin() } finally { if (browserHolder.isInitialized()) browserHolder.value.closeAndJoin() } }
    }
}

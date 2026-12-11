package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import com.anilili.data.remote.readCancellable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

/** Construct separately per source. Injected transports are for trusted test routing, never AppGraph's account client. */
internal class SourceHttpBroker(transport: OkHttpClient = OkHttpClient.Builder().withLegacyTrustAnchors().dns(AppDns).build()) : java.io.Closeable {
    @Volatile private var closed = false
    private val client = transport.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .proxy(Proxy.NO_PROXY).dns(SourceNetworkGuard(transport.dns)).connectionPool(ConnectionPool())
        .dispatcher(Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 2 })
        .eventListener(EventListener.NONE).cache(null).followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun fetch(payload: JsonObject): JsonElement = withContext(Dispatchers.IO) {
        check(!closed) { "Source HTTP broker is closed" }
        // The pinned predecessor treats browser/responseType as hints and always fetches HTTP text.
        val rawUrl = payload.getValue("url").jsonPrimitive.content
        require(rawUrl.length <= 8192 && rawUrl.none { it <= ' ' || it == '\\' || it == '\u007f' })
        var url = rawUrl.toHttpUrl().also(::requireSourceUrl)
        var method = payload["method"]?.jsonPrimitive?.contentOrNull ?: "GET"
        require(method in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"))
        val bodyText = payload["body"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        require(bodyText == null || Charsets.UTF_8.newEncoder().canEncode(bodyText))
        val bodyBytes = bodyText?.toByteArray(Charsets.UTF_8)
        require(bodyBytes == null || bodyBytes.size <= 512 * 1024) { "Source request byte limit" }
        require(method !in setOf("GET", "HEAD") || bodyBytes == null)
        var headers = sourceRequestHeaders(payload["headers"]?.jsonObject ?: JsonObject(emptyMap()))
        var body = if (method in setOf("GET", "HEAD")) null else
            (bodyBytes ?: byteArrayOf()).toRequestBody(headers["Content-Type"]?.toMediaTypeOrNull())
        val follow = payload["followRedirects"]?.jsonPrimitive?.booleanOrNull != false
        val requestedTimeout = payload["timeoutMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        require(requestedTimeout.isFinite() && requestedTimeout in 0.0..60_000.0)
        val timeout = requestedTimeout.toLong()
        val requestClient = if (timeout == 0L) client else client.newBuilder().callTimeout(minOf(timeout, 20_000), TimeUnit.MILLISECONDS).build()
        for (redirect in 0..5) {
            requireSourceUrl(url)
            val request = Request.Builder().url(url).headers(headers).method(method, body).build()
            val result = requestClient.newCall(request).readCancellable { response ->
                require(response.request.url == url) { "Source transport changed target" }
                if (follow && response.code in setOf(301, 302, 303, 307, 308) && response.header("Location") != null) {
                    FetchResult.Redirect(response.code, requireNotNull(url.resolve(response.header("Location")!!)))
                } else FetchResult.Content(readResponse(response))
            }
            when (result) {
                is FetchResult.Content -> return@withContext result.value
                is FetchResult.Redirect -> {
                    require(redirect < 5) { "Source redirect limit" }
                    requireSourceUrl(result.url)
                    if (result.status == 303 && method != "HEAD" || result.status in setOf(301, 302) && method == "POST") {
                        method = "GET"; body = null
                        headers = headers.newBuilder().removeAll("Content-Type").removeAll("Content-Encoding").build()
                    }
                    if (result.url.host != url.host) {
                        require(method in setOf("GET", "HEAD")) { "Cross-origin source body redirect refused" }
                        headers = headers.newBuilder().apply {
                            headers.names().filter { it.lowercase() !in REDIRECT_HEADERS }.forEach { removeAll(it) }
                        }.build()
                    }
                    url = result.url
                }
            }
        }
        error("Source redirect limit")
    }

    override fun close() {
        closed = true
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun readResponse(response: Response): JsonObject {
        val body = response.body
        if (body.contentLength() > MAX_RESPONSE) throw IOException("Source response byte limit")
        val output = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_RESPONSE + 1 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > MAX_RESPONSE) throw IOException("Source response byte limit")
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(output.toByteArray())).toString()
        val headers = response.headers
        require(headers.size <= 128 && headers.byteCount() <= 32768)
        return buildJsonObject {
            put("status", response.code); put("statusText", response.message); put("url", response.request.url.toString()); put("body", text)
            put("headers", buildJsonObject { headers.names().forEach { put(it.lowercase(), headers.values(it).joinToString(", ")) } })
        }
    }

    private sealed interface FetchResult {
        data class Redirect(val status: Int, val url: HttpUrl) : FetchResult
        data class Content(val value: JsonObject) : FetchResult
    }

    companion object {
        private const val MAX_RESPONSE = 4 * 1024 * 1024
        private val REDIRECT_HEADERS = setOf("accept", "accept-language", "user-agent", "range")
    }
}

/** Shared request boundary for script fetches and native image/page references. */
internal fun sourceRequestHeaders(values: JsonObject): Headers {
    require(values.size <= 64)
    var total = 0
    return Headers.Builder().apply {
        values.forEach { (name, value) ->
            val text = value.jsonPrimitive.content
            require(name.lowercase() !in FORBIDDEN_SOURCE_HEADERS && name.length in 1..128 && text.length <= 8192)
            total += name.length + text.toByteArray(Charsets.UTF_8).size
            require(total <= 32768)
            add(name, text)
        }
    }.build()
}

private val FORBIDDEN_SOURCE_HEADERS = setOf("host", "connection", "content-length", "transfer-encoding", "upgrade",
    "proxy-authorization", "proxy-connection", "accept-encoding", "te", "trailer")

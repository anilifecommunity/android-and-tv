package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import com.anilili.data.remote.readCancellable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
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
    private val client = sourceHttpClient(transport)

    suspend fun fetch(payload: JsonObject): JsonElement = withContext(Dispatchers.IO) {
        check(!closed) { "Source HTTP broker is closed" }
        // The pinned predecessor treats browser/responseType as hints and always fetches HTTP text.
        val rawUrl = payload.getValue("url").jsonPrimitive.content
        require(rawUrl.length <= 8192 && rawUrl.none { it <= ' ' || it == '\\' || it == '\u007f' })
        val url = rawUrl.toHttpUrl().also(::requireSourceUrl)
        val method = payload["method"]?.jsonPrimitive?.contentOrNull ?: "GET"
        require(method in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"))
        val bodyText = payload["body"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
        require(bodyText == null || Charsets.UTF_8.newEncoder().canEncode(bodyText))
        val bodyBytes = bodyText?.toByteArray(Charsets.UTF_8)
        require(bodyBytes == null || bodyBytes.size <= 512 * 1024) { "Source request byte limit" }
        require(method !in setOf("GET", "HEAD") || bodyBytes == null)
        val headers = sourceRequestHeaders(payload["headers"]?.jsonObject ?: JsonObject(emptyMap()))
        val body = if (method in setOf("GET", "HEAD")) null else
            (bodyBytes ?: byteArrayOf()).toRequestBody(headers["Content-Type"]?.toMediaTypeOrNull())
        val follow = payload["followRedirects"]?.jsonPrimitive?.booleanOrNull != false
        val requestedTimeout = payload["timeoutMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        require(requestedTimeout.isFinite() && requestedTimeout in 0.0..60_000.0)
        val timeout = requestedTimeout.toLong()
        val requestClient = if (timeout == 0L) client else client.newBuilder().callTimeout(minOf(timeout, 20_000), TimeUnit.MILLISECONDS).build()
        request(url, method, headers, body, follow, requestClient, ::readResponse)
    }

    /** Caller owns the private staging stream and must validate decoding before promoting its bytes. */
    suspend fun copyImage(image: SourcePageImage, output: OutputStream): Long = withContext(Dispatchers.IO) {
        check(!closed) { "Source HTTP broker is closed" }
        require(image.url.length <= 8192 && image.url.none { it <= ' ' || it == '\\' || it == '\u007f' })
        val url = image.url.toHttpUrl().also(::requireSourceUrl)
        val headers = sourceRequestHeaders(JsonObject(image.headers.names().associateWith {
            JsonPrimitive(image.headers.values(it).joinToString(", "))
        }))
        request(url, "GET", headers, null, true, client) { response ->
            if (!response.isSuccessful) throw IOException("Source image request failed")
            copyResponse(response, output, MAX_SOURCE_IMAGE_BYTES)
        }
    }

    private suspend fun <T> request(initialUrl: HttpUrl, initialMethod: String, initialHeaders: Headers,
        initialBody: RequestBody?, follow: Boolean, requestClient: OkHttpClient, consume: (Response) -> T): T {
        var url = initialUrl
        var method = initialMethod
        var headers = initialHeaders
        var body = initialBody
        for (redirect in 0..5) {
            requireSourceUrl(url)
            val request = Request.Builder().url(url).headers(headers).method(method, body).build()
            val result = requestClient.newCall(request).readCancellable { response ->
                require(response.request.url == url) { "Source transport changed target" }
                require(response.headers.size <= 128 && response.headers.byteCount() <= 32768)
                if (follow && response.code in setOf(301, 302, 303, 307, 308) && response.header("Location") != null) {
                    FetchResult.Redirect(response.code, requireNotNull(url.resolve(response.header("Location")!!)))
                } else FetchResult.Content(consume(response))
            }
            when (result) {
                is FetchResult.Content -> return result.value
                is FetchResult.Redirect -> {
                    require(redirect < 5) { "Source redirect limit" }
                    requireSourceUrl(result.url)
                    if (result.status == 303 && method != "HEAD" || result.status in setOf(301, 302) && method == "POST") {
                        method = "GET"; body = null
                        headers = headers.newBuilder().removeAll("Content-Type").removeAll("Content-Encoding").build()
                    }
                    if (result.url.host != url.host) {
                        require(method in setOf("GET", "HEAD")) { "Cross-origin source body redirect refused" }
                        headers = sourceCrossOriginHeaders(headers)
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
        val output = ByteArrayOutputStream()
        copyResponse(response, output, MAX_RESPONSE)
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

    private fun copyResponse(response: Response, output: OutputStream, limit: Int): Long {
        val body = response.body
        if (body.contentLength() > limit) throw IOException("Source response byte limit")
        var size = 0
        body.byteStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - size))
                if (count < 0) break
                size += count
                if (size > limit) throw IOException("Source response byte limit")
                output.write(buffer, 0, count)
            }
        }
        return size.toLong()
    }

    private sealed interface FetchResult<out T> {
        data class Redirect(val status: Int, val url: HttpUrl) : FetchResult<Nothing>
        data class Content<T>(val value: T) : FetchResult<T>
    }

    companion object {
        private const val MAX_RESPONSE = 4 * 1024 * 1024
    }
}

internal fun sourceHttpClient(transport: OkHttpClient): OkHttpClient = transport.newBuilder()
    .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
    .proxy(Proxy.NO_PROXY).dns(SourceNetworkGuard(transport.dns)).connectionPool(ConnectionPool())
    .dispatcher(Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 2 })
    .eventListener(EventListener.NONE).cache(null).followRedirects(false).followSslRedirects(false)
    .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()

internal fun sourceCrossOriginHeaders(headers: Headers): Headers = headers.newBuilder().apply {
    headers.names().filter { it.lowercase() !in SOURCE_CROSS_ORIGIN_HEADERS }.forEach { removeAll(it) }
}.build()

private val SOURCE_CROSS_ORIGIN_HEADERS = setOf("accept", "accept-language", "user-agent", "range")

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

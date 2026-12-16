package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import androidx.media3.common.C
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import java.io.IOException
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.Collections
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

internal enum class SourceVideoResource(val limit: Long) {
    MEDIA(Long.MAX_VALUE), MANIFEST(4L * 1024 * 1024), DASH_MANIFEST(4L * 1024 * 1024), CLOCK(8192), SUBTITLE_MANIFEST(4L * 1024 * 1024), SUBTITLES(8L * 1024 * 1024), KEY(64), DRM(1024L * 1024)
}

/** Source-owned streaming only; never give a generic player the original URL or this client's builder. */
internal class SourceVideoTransport(private val source: SourceVideoSource, private val verify: suspend () -> Unit,
    transport: OkHttpClient = OkHttpClient.Builder().withLegacyTrustAnchors().dns(AppDns).build(),
    private val privateContext: NativePlaybackContext? = null) : Call.Factory, Closeable {
    private val root = try { source.url.toHttpUrl().also(::requireSourceUrl) } catch (_: Exception) { throw IOException("Source video transport unavailable") }
    private val sourceHeaders = try {
        sourceRequestHeaders(JsonObject(source.headers.names().associateWith { JsonPrimitive(source.headers.values(it).joinToString(", ")) }))
        source.headers
    }
        catch (_: Exception) { throw IOException("Source video headers unavailable") }
    private val closed = AtomicBoolean()
    private val verification = SupervisorJob()
    private val calls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val responses = ConcurrentHashMap<ResponseBody, Call>()
    private val transfers = Semaphore(2, true)
    private class ReferenceHeaders(val target: HttpUrl, val headers: Headers) {
        override fun toString() = "SourceReferenceHeaders"
    }
    private class DrmPost(val owner: SourceLicenseDrm, val target: HttpUrl) {
        override fun toString() = "SourceDrmPost"
    }
    @Volatile private var checkedAt = 0L
    private val client = sourceHttpClient(transport).newBuilder().retryOnConnectionFailure(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(0, TimeUnit.MILLISECONDS).readTimeout(15, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) { calls += call; if (closed.get()) call.cancel() }
            override fun callEnd(call: Call) { calls -= call }
            override fun callFailed(call: Call, ioe: IOException) { calls -= call }
        }).apply { interceptors().add(0, Interceptor { chain -> guarded(chain) }) }.build()
    init { try { privateContext?.attach(this) } catch (failure: Throwable) { close(); throw failure } }

    private fun current(force: Boolean = false) {
        if (closed.get()) throw IOException("Source video session retired")
        try { privateContext?.requireCurrent() } catch (_: Exception) { throw IOException("Source video session retired") }
        val now = System.nanoTime()
        if (force || now - checkedAt >= 500_000_000L) {
            try { runBlocking(verification) { withTimeout(5000) { verify() } } } catch (_: Exception) { throw IOException("Source video session retired") }
            if (closed.get()) throw IOException("Source video session retired")
            checkedAt = now
        }
    }

    override fun newCall(request: Request): Call = client.newCall(request)
    fun newCall(request: Request, resource: SourceVideoResource, headers: Headers = Headers.Builder().build()): Call {
        val checked = sourceRequestHeaders(JsonObject(headers.names().associateWith { JsonPrimitive(headers.values(it).joinToString(", ")) }))
        return client.newCall(request.newBuilder().tag(SourceVideoResource::class.java, resource)
            .tag(ReferenceHeaders::class.java, ReferenceHeaders(request.url, checked)).build())
    }
    internal fun requireCurrent() = current(true)
    internal fun checkCurrent() = current()
    internal fun drm(): SourceVideoDrm? { current(true); return source.drm }
    internal fun licenseResponse(drm: SourceLicenseDrm, challenge: ByteArray): ByteArray {
        val type = when (drm.uuid) { C.CLEARKEY_UUID -> "application/json"; C.PLAYREADY_UUID -> "text/xml"; else -> "application/octet-stream" }
        val headers = Headers.Builder().add("Content-Type", type).apply {
            if (drm.uuid == C.PLAYREADY_UUID) add("SOAPAction", "http://schemas.microsoft.com/DRM/2007/03/protocols/AcquireLicense")
            drm.headers.forEach { (name, value) -> set(name, value) }
        }.build()
        return drmPost(drm, drm.url, challenge, headers)
    }
    internal fun provisionResponse(drm: SourceLicenseDrm, url: String, signedRequest: ByteArray): ByteArray {
        require(signedRequest.size <= 65536 && url.length <= 8192)
        val target = (url + "&signedRequest=" + signedRequest.decodeToString(throwOnInvalidSequence = true)).toHttpUrl().also(::requireSourceUrl)
        require(target.toString().length <= 65536)
        return drmPost(drm, target, byteArrayOf(), Headers.Builder().build())
    }
    private fun drmPost(drm: SourceLicenseDrm, target: HttpUrl, data: ByteArray, headers: Headers): ByteArray {
        current(true); require(source.drm === drm && data.size <= 65536); requireSourceUrl(target)
        val bytes = data.copyOf()
        try {
            val request = Request.Builder().url(target).headers(headers).post(bytes.toRequestBody(headers["Content-Type"]?.toMediaType()))
                .tag(DrmPost::class.java, DrmPost(drm, target)).tag(SourceVideoResource::class.java, SourceVideoResource.DRM).build()
            val call = client.newCall(request).also { it.timeout().timeout(30, TimeUnit.SECONDS) }
            return call.execute().use { response ->
                require(response.isSuccessful); val result = response.body.bytes()
                try { current(true); result } catch (failure: Throwable) { result.fill(0); throw failure }
            }
        } catch (_: Exception) { throw IOException("Source DRM request unavailable") }
        finally { bytes.fill(0) }
    }
    internal val subtitleSkewSeconds: Double get() = source.subtitleSkewSeconds ?: 0.0
    internal val subtitleSkewAfterSeconds: Double get() = source.subtitleSkewAfterSeconds ?: 0.0

    private fun guarded(chain: Interceptor.Chain): Response {
        var acquired = false
        try {
            current(true)
            while (!transfers.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                if (chain.call().isCanceled()) throw IOException("Source video request cancelled")
                current()
            }
            acquired = true
            var request = chain.request()
            val drm = request.tag(DrmPost::class.java)
            if (drm != null) require(drm.owner === source.drm && drm.target == request.url && requireNotNull(request.body).contentLength() in 0L..65536L)
            val rootManifest = request.url == root && source.container == SourceVideoContainer.HLS
            require(request.method in setOf("GET", "HEAD") || drm != null && request.method == "POST")
            requireSourceUrl(request.url)
            request = if (drm != null) request else if (request.url.host == root.host) request.newBuilder().apply {
                sourceHeaders.names().forEach { name -> if (!name.equals("Range", true) || request.header(name) == null) {
                    removeHeader(name); sourceHeaders.values(name).forEach { addHeader(name, it) }
                } }
            }.build() else request.newBuilder().headers(sourceCrossOriginHeaders(request.headers)).build()
            // Owned reference headers apply only to their original URL. Redirects strip secrets
            // through the same cross-origin policy as ordinary source requests.
            request.tag(ReferenceHeaders::class.java)?.let { reference ->
                require(reference.target == request.url)
                request = request.newBuilder().apply {
                    reference.headers.forEach { (name, value) ->
                        if (!name.equals("Range", true) || request.header(name) == null) header(name, value)
                    }
                }.build()
            }
            for (redirect in 0..5) {
                current(true); requireSourceUrl(request.url)
                // Per-hop cookies come from the same encrypted original-profile/package owner.
                // Keep the baseline request free of jar-injected cookies across redirects, and
                // retain an explicit SDK header instead of silently replacing it in OkHttp's bridge.
                val cookies = privateContext?.cookies?.loadForRequest(request.url).orEmpty()
                val outgoing = if (request.header("Cookie") == null && cookies.isNotEmpty()) request.newBuilder()
                    .header("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" }).build() else request
                val response = chain.proceed(outgoing)
                try {
                    require(response.request.url == request.url && response.headers.size <= 128 && response.headers.byteCount() <= 32768)
                    current(true)
                    val received = Cookie.parseAll(request.url, response.headers)
                    if (received.isNotEmpty()) privateContext?.cookies?.saveFromResponse(request.url, received)
                    val location = response.header("Location")
                    if (response.code in setOf(301, 302, 303, 307, 308) && location != null) {
                        require(redirect < 5)
                        val next = requireNotNull(request.url.resolve(location)).also(::requireSourceUrl)
                        if (drm != null) require(response.code in setOf(307, 308) && next.host == request.url.host && next.port == request.url.port)
                        request = request.newBuilder().url(next).apply {
                            if (next.host != response.request.url.host) headers(sourceCrossOriginHeaders(request.headers))
                        }.build()
                        response.close()
                        continue
                    }
                    val body = response.body
                    if (body == null) { transfers.release(); acquired = false; return response }
                    val type = body.contentType()?.toString().orEmpty().lowercase()
                    val path = response.request.url.encodedPath.lowercase()
                    val inferredLimit = when {
                        path.endsWith(".m3u8") || path.endsWith(".mpd") || "mpegurl" in type || "dash+xml" in type || rootManifest -> 4L * 1024 * 1024
                        path.endsWith(".vtt") || path.endsWith(".srt") || "vtt" in type || "subrip" in type -> 8L * 1024 * 1024
                        else -> Long.MAX_VALUE
                    }
                    val limit = minOf(inferredLimit, request.tag(SourceVideoResource::class.java)?.limit ?: Long.MAX_VALUE)
                    require(body.contentLength() <= limit)
                    val released = AtomicBoolean()
                    fun release() { if (released.compareAndSet(false, true)) transfers.release() }
                    lateinit var guardedBody: ResponseBody
                    val input = object : ForwardingSource(body.source()) {
                        var bytes = 0L
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            try {
                                current()
                                val count = super.read(sink, minOf(byteCount, (limit - bytes).coerceAtLeast(0) + if (limit == Long.MAX_VALUE) 0 else 1))
                                if (count > 0) { bytes += count; require(bytes <= limit) }
                                current()
                                return count
                            } catch (error: Throwable) {
                                chain.call().cancel(); try { close() } catch (_: Exception) { }
                                if (error is Error) throw error
                                throw IOException("Source video read failed")
                            }
                        }
                        override fun close() { try { super.close() } finally { responses.remove(guardedBody); release() } }
                    }.buffer()
                    guardedBody = object : ResponseBody() {
                        override fun contentType(): MediaType? = body.contentType()
                        override fun contentLength(): Long = body.contentLength()
                        override fun source(): BufferedSource = input
                    }
                    responses[guardedBody] = chain.call()
                    acquired = false
                    if (closed.get()) { chain.call().cancel(); guardedBody.close(); throw IOException("Source video session retired") }
                    return response.newBuilder().body(guardedBody).build()
                } catch (error: Throwable) { response.close(); throw error }
            }
            throw IOException("Source redirect limit")
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt(); throw InterruptedIOException("Source video request cancelled")
        } catch (_: Exception) { throw IOException("Source video request failed") }
        finally { if (acquired) transfers.release() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                verification.cancel(); calls.forEach { it.cancel() }
                val active = responses.entries.map { it.key to it.value }
                active.map { it.second }.distinct().forEach { it.cancel() }
                active.forEach { try { it.first.close() } catch (_: Exception) { } }
                responses.clear()
                client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
            }
            finally { privateContext?.close() }
        }
    }
}

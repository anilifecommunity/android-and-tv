package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import java.io.IOException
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
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer

internal enum class SourceVideoResource(val limit: Long) {
    MEDIA(Long.MAX_VALUE), MANIFEST(4L * 1024 * 1024), SUBTITLE_MANIFEST(4L * 1024 * 1024), SUBTITLES(8L * 1024 * 1024), KEY(64)
}

/** Source-owned streaming only; never give a generic player the original URL or this client's builder. */
internal class SourceVideoTransport(private val source: SourceVideoSource, private val verify: suspend () -> Unit,
    transport: OkHttpClient = OkHttpClient.Builder().withLegacyTrustAnchors().dns(AppDns).build()) : Call.Factory, AutoCloseable {
    private val root = try { source.url.toHttpUrl().also(::requireSourceUrl) } catch (_: Exception) { throw IOException("Source video transport unavailable") }
    private val sourceHeaders = try {
        sourceRequestHeaders(JsonObject(source.headers.names().associateWith { JsonPrimitive(source.headers.values(it).joinToString(", ")) }))
        source.headers
    }
        catch (_: Exception) { throw IOException("Source video headers unavailable") }
    private val closed = AtomicBoolean()
    private val verification = SupervisorJob()
    private val calls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
    private val transfers = Semaphore(2, true)
    @Volatile private var checkedAt = 0L
    private val client = sourceHttpClient(transport).newBuilder().retryOnConnectionFailure(false)
        .callTimeout(0, TimeUnit.MILLISECONDS).readTimeout(15, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) { calls += call; if (closed.get()) call.cancel() }
            override fun callEnd(call: Call) { calls -= call }
            override fun callFailed(call: Call, ioe: IOException) { calls -= call }
        }).apply { interceptors().add(0, Interceptor { chain -> guarded(chain) }) }.build()

    private fun current(force: Boolean = false) {
        if (closed.get()) throw IOException("Source video session retired")
        val now = System.nanoTime()
        if (force || now - checkedAt >= 500_000_000L) {
            try { runBlocking(verification) { withTimeout(5000) { verify() } } } catch (_: Exception) { throw IOException("Source video session retired") }
            if (closed.get()) throw IOException("Source video session retired")
            checkedAt = now
        }
    }

    override fun newCall(request: Request): Call = client.newCall(request)
    fun newCall(request: Request, resource: SourceVideoResource): Call = client.newCall(request.newBuilder().tag(SourceVideoResource::class.java, resource).build())
    internal fun requireCurrent() = current(true)
    internal fun checkCurrent() = current()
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
            val rootManifest = request.url == root && source.container == SourceVideoContainer.HLS
            require(request.method in setOf("GET", "HEAD"))
            requireSourceUrl(request.url)
            request = if (request.url.host == root.host) request.newBuilder().apply {
                sourceHeaders.names().forEach { name -> if (!name.equals("Range", true) || request.header(name) == null) {
                    removeHeader(name); sourceHeaders.values(name).forEach { addHeader(name, it) }
                } }
            }.build() else request.newBuilder().headers(sourceCrossOriginHeaders(request.headers)).build()
            for (redirect in 0..5) {
                current(true); requireSourceUrl(request.url)
                val response = chain.proceed(request)
                try {
                    require(response.request.url == request.url && response.headers.size <= 128 && response.headers.byteCount() <= 32768)
                    val location = response.header("Location")
                    if (response.code in setOf(301, 302, 303, 307, 308) && location != null) {
                        require(redirect < 5)
                        val next = requireNotNull(request.url.resolve(location)).also(::requireSourceUrl)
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
                        override fun close() { try { super.close() } finally { release() } }
                    }.buffer()
                    val guardedBody = object : ResponseBody() {
                        override fun contentType(): MediaType? = body.contentType()
                        override fun contentLength(): Long = body.contentLength()
                        override fun source(): BufferedSource = input
                    }
                    acquired = false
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
            verification.cancel(); calls.forEach { it.cancel() }; client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        }
    }
}

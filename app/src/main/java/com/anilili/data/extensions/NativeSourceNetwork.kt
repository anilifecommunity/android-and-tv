package com.anilili.data.extensions

import com.anilili.data.remote.AppDns
import com.anilili.data.remote.LegacyTrustAnchors.withLegacyTrustAnchors
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okio.ForwardingSource
import okio.buffer

/** Private per-call SDK client. Native code remains trusted app code, not a network sandbox. */
internal class NativeSourceNetwork(private val context: NativePrivateAccess,
    now: () -> Long = System::currentTimeMillis, session: String = context.cookieSession) : Closeable {
    private val closed = AtomicBoolean(false)
    private val responses = mutableMapOf<ResponseBody, Call>()
    private val cookies = NativeSourceCookies(context, now, session, ::current)
    private val requestHeaders = NativeSourceRequestHeaders(cookies)
    val client: OkHttpClient = OkHttpClient.Builder().withLegacyTrustAnchors()
        .dns(SourceNetworkGuard(AppDns)).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 4 })
        .cookieJar(cookies).connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            current(); publicUrl(chain.request().url)
            val response = chain.proceed(requestHeaders.bind(chain.request()))
            try {
                current()
                requireBodySize(response.body.contentLength())
                val body = OwnedBody(response.body)
                synchronized(responses) {
                    if (closed.get() || responses.size >= 32) throw IOException("Native response lifetime limit")
                    responses[body] = chain.call()
                }
                response.newBuilder().body(body).build()
            } catch (failure: Throwable) { response.close(); throw failure }
        }
        .addNetworkInterceptor { chain ->
            current(); publicUrl(chain.request().url); chain.proceed(chain.request())
        }.addNetworkInterceptor(requestHeaders).build()
    init { context.onClose(this) }

    private fun current() {
        if (closed.get()) throw IOException("Native source network was retired")
        try { context.requireCurrent() } catch (_: Exception) { throw IOException("Native source private context was retired") }
    }
    private fun publicUrl(url: HttpUrl) {
        try { requireSourceUrl(url) } catch (_: IllegalArgumentException) { throw IOException("Native source requires public HTTPS") }
    }
    private fun requireBodySize(size: Long) { if (size > MAX_BODY_BYTES) throw IOException("Native response byte limit") }

    private inner class OwnedBody(private val body: ResponseBody) : ResponseBody() {
        private val input by lazy {
            object : ForwardingSource(body.source()) {
                private var bytes = 0L
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    current()
                    // Bound decoded bytes after OkHttp's transparent gzip handling.
                    val count = super.read(sink, minOf(byteCount, MAX_BODY_BYTES - bytes + 1))
                    if (count > 0) bytes += count
                    if (bytes > MAX_BODY_BYTES) { close(); throw IOException("Native response byte limit") }
                    return count
                }
                override fun close() { try { super.close() } finally { synchronized(responses) { responses.remove(this@OwnedBody) } } }
            }.buffer()
        }
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun source() = input
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        client.dispatcher.cancelAll()
        val active = synchronized(responses) { responses.toList().also { responses.clear() } }
        // Dispatcher no longer lists an asynchronous call after it delivered response headers.
        // Retain/cancel the actual calls too, before closing a concurrently blocked body reader.
        active.map { it.second }.distinct().forEach { it.cancel() }
        active.forEach { try { it.first.close() } catch (_: Exception) { } }
        client.connectionPool.evictAll()
        context.release(this)
    }
    private companion object {
        const val MAX_BODY_BYTES = 8L * 1024 * 1024
    }
}

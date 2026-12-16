package com.anilili.playback

import android.content.Context
import com.anilili.data.AppGraph
import com.anilili.diagnostics.DiagnosticsLog
import com.anilili.data.extensions.SourceVideoResource
import com.anilili.data.extensions.SourceVideoTransport
import com.anilili.data.extensions.requireSourceUrl
import com.anilili.data.extensions.sourceRequestHeaders
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Headers
import okhttp3.Protocol
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

private const val IDLE_SHUTDOWN_MS = 6 * 60 * 60 * 1000L
internal fun streamProxyIsIdle(active: Int, elapsedMillis: Long): Boolean = active == 0 && elapsedMillis >= IDLE_SHUTDOWN_MS

private val sourceIdentifierSockets = object : javax.net.SocketFactory() {
    private fun denied(): Nothing = throw IOException("Source identifiers cannot open sockets")
    override fun createSocket(): Socket = denied()
    override fun createSocket(host: String?, port: Int): Socket = denied()
    override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int): Socket = denied()
    override fun createSocket(host: InetAddress?, port: Int): Socket = denied()
    override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int): Socket = denied()
}

/**
 * A loopback HTTP server that lends this app's request headers to another player.
 *
 * The players this app hands episodes to fetch the stream themselves, and almost none of them can
 * be told to send a header. VLC in particular has no way at all: its whole external contract is
 * `item_location`, `subtitles_location`, `title`, `from_start`, `position`, `opened_position` and
 * `disable_hardware`, so the `Referer` these CDNs gate on cannot reach it and every gated source
 * answered it 403 while the same URL played here. Measured on one: bare and with a user agent alone
 * both 403, with `Referer: https://megaplay.buzz/` 200.
 *
 * So the other player is given a `127.0.0.1` address instead of the CDN's, and this serves it,
 * making the real request with the headers attached. Playlists are rewritten on the way through
 * ([rewriteHlsPlaylist]) so segments and keys come back here too — lending headers to the manifest
 * alone would only move the 403 one request along.
 *
 * **This is not an open proxy.** It binds the loopback interface, so only apps on this device can
 * reach it, and it will only fetch URLs this app has already registered under an unguessable token.
 * A request naming any other URL has nothing to name it with.
 */
internal object LocalStreamProxy {

    /** One upstream URL and the headers to fetch it with. */
    private data class Entry(val url: String, val headers: Map<String, String>, val source: SourceSession? = null,
        val resource: SourceVideoResource = SourceVideoResource.MEDIA, val adjustSubtitleTiming: Boolean = false)

    internal class SourceSession internal constructor(remote: String, resource: SourceVideoResource,
        internal val upstream: SourceVideoTransport, internal val boundPort: Int) : AutoCloseable {
        val key = freshToken()
        @Volatile internal var retired = false
        internal var references = 0
        internal var characters = 0L
        internal val dash = SourceDashReferences(this, { count, weight ->
            check(!retired && count <= 10000 - references && characters + weight <= 2L * 1024 * 1024) { "Source playback reference budget exceeded" }
            references += count; characters += weight
        })
        internal val subtitles = mutableSetOf<String>()
        @Volatile private var composition: SourcePlayerComposition? = null
        internal val responses = Collections.newSetFromMap(ConcurrentHashMap<ResponseBody, Boolean>())
        internal val nativePending = ConcurrentHashMap<okhttp3.Call, okhttp3.Call>()
        internal val nativeClient = lazy {
            OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
                .socketFactory(sourceIdentifierSockets)
                .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 2 })
                .dns { throw IOException("Source native routing unavailable") }
                .eventListener(object : okhttp3.EventListener() {
                    override fun canceled(call: okhttp3.Call) { nativePending[call]?.cancel() }
                })
                .addInterceptor { chain -> sourceResponse(key, chain.request(), chain.call()) }.build()
        }
        val url = registerReference(remote, resource)
        fun configureComposition(value: SourcePlayerComposition) = synchronized(this) {
            upstream.requireCurrent(); check(!retired && composition == null)
            require((value.parts + value.audio).all { sourceEntry(key, it.uri)?.source === this })
            composition = value
        }
        internal fun composition(): SourcePlayerComposition? { upstream.requireCurrent(); check(!retired); return composition }
        fun registerReference(remote: String, resource: SourceVideoResource = SourceVideoResource.MEDIA, adjustSubtitleTiming: Boolean = false,
            headers: Headers = Headers.Builder().build()): String {
            val address = try { remote.toHttpUrl().also(::requireSourceUrl).toString() }
                catch (_: Exception) { throw IOException("Source playback reference unavailable") }
            val checked = sourceRequestHeaders(JsonObject(headers.names().associateWith { JsonPrimitive(headers.values(it).joinToString(", ")) }))
            return register(address, checked.names().associateWith { checked.values(it).joinToString(", ") }, boundPort, this, resource, adjustSubtitleTiming)
        }
        override fun close() = synchronized(this) {
            if (!retired) {
                retired = true
                sourceSessions.remove(key, this)
                subtitles.clear()
                composition = null
                dash.clear()
                nativePending.values.toList().forEach { it.cancel() }
                responses.toList().forEach { runCatching { it.close() } }
                if (nativeClient.isInitialized()) {
                    nativeClient.value.dispatcher.cancelAll()
                    nativeClient.value.connectionPool.evictAll()
                    nativeClient.value.dispatcher.executorService.shutdownNow()
                }
                entries.entries.filter { it.value.source === this }.forEach { (token, entry) ->
                    entries.remove(token, entry); tokens.remove(entry, token)
                }
                upstream.close()
                nativePending.clear()
            }
        }
        override fun toString() = "SourceVideoProxySession"
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val tokens = ConcurrentHashMap<Entry, String>()
    private val sourceSessions = ConcurrentHashMap<String, SourceSession>()
    private val random = SecureRandom()
    private val lastRequestAt = AtomicLong(0L)
    private val activeRequests = AtomicInteger()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var port: Int = 0
    @Volatile private var appContext: Context? = null

    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "anilili-stream-proxy").apply { isDaemon = true }
    }
    private val writeWatchdogs = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "anilili-stream-proxy-watchdog").apply { isDaemon = true }
    }

    /**
     * Fetches with no call timeout and no cache, unlike [AppGraph.httpClient].
     *
     * An episode is a long read and the shared client's 45-second call timeout would cut a segment
     * off mid-body; the shared cache would keep megabytes of media that only ever passes straight
     * through to the other player.
     */
    private val client: OkHttpClient by lazy {
        AppGraph.httpClient.newBuilder()
            .cache(null)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * The address to hand another player for [url], or [url] itself when nothing would be gained.
     *
     * Standing in the middle of a stream that plays perfectly well without it would only add a
     * failure point, so a request with no headers to lend is passed through untouched.
     */
    fun publish(context: Context, url: String, headers: Map<String, String>): String {
        val usable = headers.filter { (key, value) -> key.isNotBlank() && value.isNotBlank() }
        if (!needsLocalStreamProxy(usable) || !url.startsWith("http", ignoreCase = true)) return url
        val running = runCatching { ensureRunning() }.getOrElse { error ->
            // Better the original URL than none: without headers it may still be an ungated source.
            DiagnosticsLog.throwable("LocalStreamProxy could not bind, handing over the direct URL", error)
            return url
        }
        lastRequestAt.set(System.currentTimeMillis())
        val published = register(url, usable, running)
        appContext = context.applicationContext
        if (!LocalStreamProxyService.start(context)) {
            DiagnosticsLog.event("LocalStreamProxy foreground lifetime could not start; using direct URL")
            return url
        }
        return published
    }

    /** Native source playback owns its relay; failure never hands an unguarded original URL to a player. */
    @Synchronized
    fun publishSource(url: String, resource: SourceVideoResource, transport: SourceVideoTransport): SourceSession {
        try {
            require(resource in setOf(SourceVideoResource.MEDIA, SourceVideoResource.MANIFEST, SourceVideoResource.DASH_MANIFEST))
            requireSourceUrl(url.toHttpUrl())
            return SourceSession(url, resource, transport, ensureRunning()).also { sourceSessions[it.key] = it }
        } catch (_: Exception) { transport.close(); throw IOException("Source playback relay unavailable") }
    }

    private fun sourceEntry(key: String, address: String): Entry? {
        val owner = sourceSessions[key]?.takeUnless { it.retired } ?: return null
        owner.dash.resolve(address)?.let { return Entry(it.url.toString(), emptyMap(), owner, it.resource) }
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        if (uri.scheme != "http" || uri.host != "127.0.0.1" || uri.port != port || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val token = uri.rawPath?.removePrefix("/")?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return null
        return entries[token]?.takeIf { it.source?.let { source -> source.key == key && !source.retired } == true }
    }

    internal fun ownsSourceUri(key: String, address: String): Boolean = sourceEntry(key, address) != null
    internal fun requireSourceUri(key: String, address: String) {
        val session = sourceSessions[key] ?: throw IOException("Source playback resource unavailable")
        if (sourceEntry(key, address)?.source !== session && synchronized(session) { address !in session.subtitles })
            throw IOException("Source playback resource unavailable")
        session.upstream.requireCurrent()
    }

    internal fun checkSourceSession(key: String) {
        val session = sourceSessions[key] ?: throw IOException("Source playback resource unavailable")
        session.upstream.checkCurrent()
    }

    /** The opaque HTTP URI is an identifier: this factory never connects to loopback or uses cleartext. */
    internal fun sourceCalls(key: String): okhttp3.Call.Factory = object : okhttp3.Call.Factory {
        override fun newCall(request: Request): okhttp3.Call =
            (sourceSessions[key]?.nativeClient?.value ?: retiredSourceClient).newCall(request)
    }

    internal fun sourceDrmConfiguration(key: String, address: String): androidx.media3.common.MediaItem.DrmConfiguration? {
        val session = sourceSessions[key] ?: throw IOException("Source DRM session unavailable")
        require(address == session.url && !session.retired)
        return session.upstream.drm()?.let { androidx.media3.common.MediaItem.DrmConfiguration.Builder(it.uuid).build() }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun sourceDrmManager(key: String, address: String): androidx.media3.exoplayer.drm.DrmSessionManager {
        val session = sourceSessions[key] ?: throw IOException("Source DRM session unavailable")
        val entry = sourceEntry(key, address) ?: throw IOException("Source DRM session unavailable")
        require(entry.source === session && !session.retired && entry.resource in setOf(SourceVideoResource.MEDIA, SourceVideoResource.MANIFEST, SourceVideoResource.DASH_MANIFEST))
        return sourceDrmSessionManager(session.upstream, address)
    }

    internal fun sourceComposition(key: String, address: String): SourcePlayerComposition? {
        val session = sourceSessions[key] ?: throw IOException("Source player session unavailable")
        require(address == session.url && !session.retired)
        return session.composition()
    }

    private val retiredSourceClient by lazy {
        OkHttpClient.Builder().addInterceptor { throw IOException("Source playback resource unavailable") }.build()
    }

    private fun sourceResponse(key: String, request: Request, nativeCall: okhttp3.Call? = null): Response {
        var pending: Response? = null
        var leased: ResponseBody? = null
        var delivered = false
        var releasePending: () -> Unit = {}
        try {
            require(request.method in setOf("GET", "HEAD"))
            val entry = sourceEntry(key, request.url.toString()) ?: throw IOException()
            val source = requireNotNull(entry.source)
            source.upstream.requireCurrent()
            val whole = entry.adjustSubtitleTiming || entry.resource in setOf(SourceVideoResource.MANIFEST, SourceVideoResource.DASH_MANIFEST, SourceVideoResource.SUBTITLE_MANIFEST)
            val builder = Request.Builder().url(entry.url)
            if (whole) builder.header("Range", "bytes=0-") else {
                request.headers.forEach { (name, value) -> if (name.lowercase() in FORWARDABLE) builder.header(name, value) }
                if (request.method == "HEAD") builder.head()
            }
            val upstreamCall = source.upstream.newCall(builder.build(), entry.resource, Headers.Builder().apply {
                entry.headers.forEach { (name, value) -> add(name, value) }
            }.build())
            if (nativeCall != null) {
                source.nativePending[nativeCall] = upstreamCall
                releasePending = { source.nativePending.remove(nativeCall, upstreamCall) }
                if (nativeCall.isCanceled()) upstreamCall.cancel()
            }
            val remote = upstreamCall.execute().also { pending = it }
            require(remote.code in 200..299)
            var body = requireNotNull(remote.body)
            var rewritten: ByteArray? = null
            if (entry.adjustSubtitleTiming) {
                val bytes = body.bytes()
                if (remote.code == 206) require(remote.header("Content-Range") == "bytes 0-${bytes.size - 1}/${bytes.size}")
                rewritten = materializeSubtitleSkew(bytes.decodeToString(throwOnInvalidSequence = true),
                    source.upstream.subtitleSkewSeconds, source.upstream.subtitleSkewAfterSeconds).encodeToByteArray()
                require(rewritten.size.toLong() <= SourceVideoResource.SUBTITLES.limit)
            } else if (entry.resource == SourceVideoResource.DASH_MANIFEST) {
                val buffered = body.byteStream().readBody(ByteArray(0), MAX_PLAYLIST_BYTES)
                require(buffered.complete)
                if (remote.code == 206) require(remote.header("Content-Range") == "bytes 0-${buffered.bytes.size - 1}/${buffered.bytes.size}")
                rewritten = rewriteSourceDashManifest(buffered.bytes.decodeToString(throwOnInvalidSequence = true), remote.request.url.toString(), source.dash,
                    protected = source.upstream.drm() != null).encodeToByteArray()
            } else if (request.method != "HEAD" || whole) {
                val hls = entry.resource !in setOf(SourceVideoResource.KEY, SourceVideoResource.SUBTITLES) &&
                    looksLikeHlsPlaylist(remote.header("Content-Type"), remote.peekBody(PLAYLIST_SNIFF_BYTES.toLong()).bytes())
                if (hls) {
                    val buffered = body.byteStream().readBody(ByteArray(0), MAX_PLAYLIST_BYTES)
                    require(buffered.complete)
                    if (remote.code == 206) require(remote.header("Content-Range") == "bytes 0-${buffered.bytes.size - 1}/${buffered.bytes.size}")
                    rewritten = rewriteHlsPlaylist(buffered.bytes.decodeToString(), remote.request.url.toString(),
                        register = { source.registerReference(it) }, strict = true, registerResource = { address, role ->
                            source.registerReference(address, if (entry.resource == SourceVideoResource.SUBTITLE_MANIFEST && role == SourceVideoResource.MEDIA)
                                SourceVideoResource.SUBTITLES else role)
                        }).encodeToByteArray()
                } else require(!whole || remote.code == 200)
            }
            val headers = Headers.Builder()
            (PASSTHROUGH + "Content-Type").forEach { name -> remote.header(name)?.let { headers.add(name, it) } }
            val code = if (rewritten != null) 200 else remote.code
            if (rewritten != null) {
                val type = body.contentType()
                remote.close()
                body = rewritten.toResponseBody(type)
                headers.removeAll("Content-Range").removeAll("Accept-Ranges").set("Content-Length", rewritten.size.toString())
            }
            if (request.method == "HEAD") {
                val type = body.contentType()
                body.close()
                body = ByteArray(0).toResponseBody(type)
            }
            source.upstream.requireCurrent()
            leased = sourceBody(source, body, releasePending)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message(reason(code))
                .headers(headers.build()).body(leased).build()
            delivered = true
            return response
        } catch (_: Exception) { throw IOException("Source playback resource unavailable") }
        finally { if (!delivered) { releasePending(); try { leased?.close() } finally { pending?.close() } } }
    }

    private fun sourceBody(source: SourceSession, body: ResponseBody, releasePending: () -> Unit): ResponseBody {
        val released = AtomicBoolean()
        lateinit var leased: ResponseBody
        val input = object : ForwardingSource(body.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                try {
                    check(!source.retired); source.upstream.checkCurrent()
                    val count = super.read(sink, byteCount)
                    check(!source.retired); source.upstream.checkCurrent()
                    return count
                } catch (_: Exception) { runCatching { close() }; throw IOException("Source playback resource unavailable") }
            }
            override fun close() {
                try { super.close() } finally {
                    if (released.compareAndSet(false, true)) {
                        source.responses.remove(leased)
                        releasePending()
                        activeRequests.decrementAndGet(); lastRequestAt.set(System.currentTimeMillis())
                    }
                }
            }
        }.buffer()
        leased = object : ResponseBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun source() = input
        }
        synchronized(source) { check(!source.retired); source.responses += leased; activeRequests.incrementAndGet() }
        return leased
    }

    /** Only native attachment actions may grant an exact private caption, never a directory. */
    internal fun grantSourceSubtitle(key: String, context: Context, address: String) {
        try {
            val session = sourceSessions[key] ?: throw IOException()
            val uri = URI(address)
            require(uri.scheme == "file" && uri.rawAuthority == null && uri.rawQuery == null && uri.rawFragment == null)
            val file = java.io.File(uri).canonicalFile
            require(file.parentFile == java.io.File(context.cacheDir, "external-subtitles").canonicalFile)
            require(file.isFile && file.length() in 1L..8L * 1024 * 1024)
            require(file.extension.lowercase() in setOf("srt", "vtt", "ass", "ssa", "ttml", "xml"))
            session.upstream.requireCurrent()
            synchronized(session) {
                require(!session.retired && (address in session.subtitles || session.subtitles.size < 64))
                session.subtitles += address
            }
        } catch (_: Exception) { throw IOException("Source playback subtitle unavailable") }
    }

    /** Registers one URL and returns its loopback address, reusing an identical entry's token. */
    private fun register(url: String, headers: Map<String, String>, port: Int, source: SourceSession? = null,
        resource: SourceVideoResource = SourceVideoResource.MEDIA, adjustSubtitleTiming: Boolean = false): String = synchronized(source ?: tokens) {
        require(!adjustSubtitleTiming || source != null && resource == SourceVideoResource.SUBTITLES)
        if (source != null) check(!source.retired && serverSocket?.isClosed == false && source.boundPort == this.port) { "Source playback relay retired" }
        val entry = Entry(url, headers, source, resource, adjustSubtitleTiming)
        val weight = url.length.toLong() + headers.entries.sumOf { it.key.length.toLong() + it.value.length }
        val token = tokens.computeIfAbsent(entry) {
            if (source != null) {
                check(source.references < 10_000 && source.characters + weight <= 2L * 1024 * 1024) { "Source playback reference budget exceeded" }
                source.references++; source.characters += weight
            }
            freshToken().also { entries[it] = entry }
        }
        "http://127.0.0.1:$port/$token"
    }

    private fun freshToken() = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    @Synchronized
    private fun ensureRunning(): Int {
        serverSocket?.takeIf { !it.isClosed }?.let { return port }
        val socket = ServerSocket()
        socket.reuseAddress = true
        // Android commonly returns ::1 from getLoopbackAddress(), while the URL handed to players
        // is deliberately 127.0.0.1. Binding the IPv6 socket and publishing the IPv4 address makes
        // every player fail with ECONNREFUSED even though this thread reports that it is listening.
        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        socket.bind(InetSocketAddress(ipv4Loopback, 0))
        serverSocket = socket
        port = socket.localPort
        lastRequestAt.set(System.currentTimeMillis())
        workers.execute { acceptLoop(socket) }
        workers.execute { reapWhenIdle(socket) }
        DiagnosticsLog.event("LocalStreamProxy listening on 127.0.0.1:$port")
        return port
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val connection = runCatching { socket.accept() }.getOrElse { return }
            workers.execute {
                var watchdog: ScheduledFuture<*>? = null
                try {
                    connection.soTimeout = SOCKET_TIMEOUT_MS
                    val output = ProgressOutputStream(BufferedOutputStream(connection.getOutputStream()))
                    watchdog = writeWatchdogs.scheduleAtFixedRate(
                        {
                            if (System.currentTimeMillis() - output.lastWriteAt.get() >= WRITE_STALL_TIMEOUT_MS) {
                                runCatching { connection.close() }
                            }
                        },
                        WRITE_STALL_TIMEOUT_MS,
                        WRITE_STALL_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS,
                    )
                    serve(connection, output)
                } catch (_: IOException) {
                    // A player that seeks or stops closes the socket mid-body constantly. That is
                    // the normal shape of this traffic, not a fault worth recording.
                } finally {
                    watchdog?.cancel(false)
                    runCatching { connection.close() }
                }
            }
        }
    }

    /**
     * Closes the server once nothing has asked it for anything in a while.
     *
     * The hand-off has no completion to listen for — the viewer simply stops watching in the other
     * app — so idleness is the only signal that the socket and the URLs behind it can go.
     */
    private fun reapWhenIdle(socket: ServerSocket) {
        while (!socket.isClosed) {
            try {
                Thread.sleep(IDLE_CHECK_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (!streamProxyIsIdle(activeRequests.get(), System.currentTimeMillis() - lastRequestAt.get())) continue
            val reaped = synchronized(this) {
                if (serverSocket !== socket) return
                if (!streamProxyIsIdle(activeRequests.get(), System.currentTimeMillis() - lastRequestAt.get())) false else {
                    sourceSessions.values.toList().forEach { it.close() }
                    entries.clear()
                    tokens.clear()
                    serverSocket = null
                    runCatching { socket.close() }
                    true
                }
            }
            if (!reaped) continue
            appContext?.let { context ->
                context.stopService(LocalStreamProxyService.intent(context))
            }
            DiagnosticsLog.event("LocalStreamProxy closed after $IDLE_SHUTDOWN_MS ms idle")
            return
        }
    }

    private fun serve(connection: Socket, output: OutputStream) {
        lastRequestAt.set(System.currentTimeMillis())
        val input = connection.getInputStream().buffered()
        val request = readRequest(input) ?: return respond(output, 400, "Bad Request")
        val entry = entries[request.token] ?: return respond(output, 404, "Not Found")
        activeRequests.incrementAndGet()
        try {
            try { relay(request, entry, output) }
            catch (error: Exception) { if (entry.source == null) throw error else throw IOException("Source playback relay failed") }
            output.flush()
        } finally { activeRequests.decrementAndGet(); lastRequestAt.set(System.currentTimeMillis()) }
    }

    private fun relay(request: ProxyRequest, entry: Entry, output: OutputStream) {
        if (entry.source != null) {
            val token = tokens[entry] ?: throw IOException("Source playback resource unavailable")
            val native = Request.Builder().url("http://127.0.0.1:$port/$token").method(request.method, null)
            request.forwardable.forEach { (name, value) -> native.header(name, value) }
            sourceResponse(entry.source.key, native.build()).use { response ->
                val body = requireNotNull(response.body)
                respondHeaders(output, response.code, response.header("Content-Type"),
                    if (request.method == "HEAD") null else body.contentLength().takeIf { it >= 0 }, passthroughHeaders(response.headers))
                if (request.method != "HEAD") body.byteStream().copyTo(output)
            }
            return
        }
        val builder = Request.Builder().url(entry.url)
        entry.headers.forEach { (name, value) -> builder.header(name, value) }
        // The client's own conditional and range headers are the only ones forwarded. Everything
        // else is this app's to state: a Referer echoed back from the other player would overwrite
        // the one that makes the request work.
        request.forwardable.forEach { (name, value) -> builder.header(name, value) }
        if (request.method == "HEAD") builder.head()

        val call = client.newCall(builder.build())
        call.execute().use { response ->
            val contentType = response.header("Content-Type")
            val passthrough = passthroughHeaders(response.headers)
            if (request.method == "HEAD") {
                respondHeaders(output, response.code, contentType, null, passthrough)
                return
            }
            val body = response.body ?: run {
                respondHeaders(output, response.code, contentType, 0L, passthrough)
                return
            }

            // Sniff only a tiny prefix. An ordinary segment or direct file begins streaming after
            // these bytes; only a response that identifies itself as HLS is retained for rewriting.
            val stream = body.byteStream()
            val prefix = stream.readHead(PLAYLIST_SNIFF_BYTES)
            val hls = looksLikeHlsPlaylist(contentType, prefix.bytes)
            val buffered = if (hls && !prefix.complete) {
                stream.readBody(prefix.bytes, MAX_PLAYLIST_BYTES)
            } else {
                prefix
            }
            if (hls && buffered.complete) {
                val rewritten = rewriteHlsPlaylist(
                    playlist = buffered.bytes.decodeToString(),
                    playlistUrl = response.request.url.toString(),
                    register = { register(it, entry.headers, port) },
                ).encodeToByteArray()
                // The rewritten playlist is a different size than the one upstream sent, so its own
                // length is stated and upstream's is dropped.
                respondHeaders(output, response.code, contentType, rewritten.size.toLong(), emptyList())
                output.write(rewritten)
                return
            }

            val length = if (buffered.complete) buffered.bytes.size.toLong() else null
            respondHeaders(output, response.code, contentType, length, passthrough)
            output.write(buffered.bytes)
            if (!buffered.complete) stream.copyTo(output)
        }
    }

    @Synchronized
    fun shutdown() {
        sourceSessions.values.toList().forEach { it.close() }
        entries.clear()
        tokens.clear()
        serverSocket?.let { runCatching { it.close() } }
        serverSocket = null
        port = 0
    }

    /** The response headers a player needs to seek: the range and length ones, and nothing else. */
    private fun passthroughHeaders(headers: okhttp3.Headers): List<Pair<String, String>> =
        PASSTHROUGH.mapNotNull { name -> headers[name]?.let { name to it } }

    private val PASSTHROUGH = listOf("Accept-Ranges", "Content-Range", "Content-Length")

    private fun respondHeaders(
        output: OutputStream,
        code: Int,
        contentType: String?,
        contentLength: Long?,
        extra: List<Pair<String, String>>,
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append(CRLF)
            contentType?.let { append("Content-Type: ").append(it).append(CRLF) }
            // Stated once, from whichever of the two sources is authoritative here: a rewritten
            // playlist is a different length than the one upstream sent.
            contentLength?.let { append("Content-Length: ").append(it).append(CRLF) }
            extra.filterNot { contentLength != null && it.first == "Content-Length" }
                .forEach { (name, value) -> append(name).append(": ").append(value).append(CRLF) }
            // Every response is close-delimited. It costs a TCP connection per segment, which on
            // loopback is nothing, and it removes any need to agree with the player about where a
            // body of unknown length ends.
            append("Connection: close").append(CRLF).append(CRLF)
        }
        output.write(head.toByteArray())
    }

    private fun respond(output: OutputStream, code: Int, reason: String) {
        output.write("HTTP/1.1 $code $reason${CRLF}Content-Length: 0${CRLF}Connection: close$CRLF$CRLF".toByteArray())
        output.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        304 -> "Not Modified"
        else -> "Status $code"
    }

    private const val CRLF = "\r\n"
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val IDLE_CHECK_MS = 30_000L
    private const val WRITE_STALL_TIMEOUT_MS = 60_000L
}

/** A User-Agent alone works directly; only identity/gating headers justify a local proxy. */
internal fun needsLocalStreamProxy(headers: Map<String, String>): Boolean = headers.any { (name, value) ->
    name.isNotBlank() && value.isNotBlank() && !name.equals("User-Agent", ignoreCase = true)
}

/** One parsed request: which registered URL it wants, and what to carry upstream with it. */
internal data class ProxyRequest(
    val method: String,
    val token: String,
    val forwardable: List<Pair<String, String>>,
)

/** The request headers that describe *which bytes* are wanted rather than who is asking. */
private val FORWARDABLE = setOf("range", "if-range", "if-none-match", "if-modified-since")

/**
 * Reads a request head, or null when it is not one this can answer.
 *
 * Only the head is read: this never has a request body to consume, and a player that sent one
 * would be doing something no player does.
 */
internal fun readRequest(input: InputStream): ProxyRequest? {
    val requestLine = readLine(input) ?: return null
    val parts = requestLine.split(' ')
    if (parts.size < 2) return null
    val method = parts[0].uppercase()
    if (method != "GET" && method != "HEAD") return null
    val token = parts[1].substringAfter('/').substringBefore('?').substringBefore('#')
    if (token.isEmpty()) return null

    val forwardable = buildList {
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val name = line.substringBefore(':', missingDelimiterValue = "")
            if (name.lowercase() in FORWARDABLE) add(name to line.substringAfter(':').trim())
        }
    }
    return ProxyRequest(method, token, forwardable)
}

/** One CRLF-terminated line, or null at end of stream. Header lines are short by definition. */
private fun readLine(input: InputStream): String? {
    val line = StringBuilder()
    while (true) {
        val next = input.read()
        if (next == -1) return line.takeIf { it.isNotEmpty() }?.toString()
        if (next == '\n'.code) return line.toString().removeSuffix("\r")
        if (line.length > MAX_HEADER_LINE) return null
        line.append(next.toChar())
    }
}

private const val MAX_HEADER_LINE = 8 * 1024

/** The start of a body, and whether that turned out to be all of it. */
internal class BodyHead(val bytes: ByteArray, val complete: Boolean)

/**
 * Reads up to [limit] bytes, reporting whether the stream ended within them.
 *
 * [BodyHead.complete] is what decides whether the caller may treat this as a playlist: rewriting a
 * body it has only part of would hand the other player a truncated one, so anything longer is
 * streamed through as media instead — and the bytes already read are still returned, because the
 * stream cannot be rewound to send them again.
 */
internal fun InputStream.readHead(limit: Int): BodyHead {
    val buffer = ByteArray(limit)
    var filled = 0
    while (filled < limit) {
        val read = read(buffer, filled, limit - filled)
        if (read == -1) return BodyHead(buffer.copyOf(filled), complete = true)
        if (read == 0) continue
        filled += read
    }
    return BodyHead(buffer, complete = false)
}

/** Continues an already-sniffed body, retaining at most [limit] bytes plus one overflow byte. */
internal fun InputStream.readBody(prefix: ByteArray, limit: Int): BodyHead {
    require(prefix.size <= limit)
    val output = ByteArrayOutputStream(minOf(limit, prefix.size + DEFAULT_BUFFER_SIZE))
    output.write(prefix)
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (output.size() <= limit) {
        val remaining = limit + 1 - output.size()
        val read = read(buffer, 0, minOf(buffer.size, remaining))
        if (read == -1) return BodyHead(output.toByteArray(), complete = true)
        if (read == 0) continue
        output.write(buffer, 0, read)
    }
    return BodyHead(output.toByteArray(), complete = false)
}

/** Lets a watchdog close a socket whose receiver has stopped consuming bytes. */
private class ProgressOutputStream(output: OutputStream) : FilterOutputStream(output) {
    val lastWriteAt = AtomicLong(System.currentTimeMillis())

    override fun write(value: Int) = track { out.write(value) }

    override fun write(buffer: ByteArray, offset: Int, length: Int) =
        track { out.write(buffer, offset, length) }

    override fun flush() = track { out.flush() }

    private inline fun track(block: () -> Unit) {
        block()
        lastWriteAt.set(System.currentTimeMillis())
    }
}

package com.anilili.data.extensions

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/** Runs after OkHttp's cookie bridge, while retaining its redirect/method/Set-Cookie handling. */
internal class NativeSourceRequestHeaders(private val cookies: CookieJar) : Interceptor {
    private class Scope(request: Request) {
        val origin = Triple(request.url.scheme, request.url.host, request.url.port)
        val explicitCookie = request.header("Cookie")
        var crossedOrigin = false
        override fun toString() = "NativeSourceRequestHeaders.Scope"
    }

    fun bind(request: Request): Request = request.newBuilder().tag(Scope::class.java, Scope(request)).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val scope = checkNotNull(request.tag(Scope::class.java)) { "Native request has no original owner" }
        if (scope.origin != Triple(request.url.scheme, request.url.host, request.url.port)) scope.crossedOrigin = true
        val outgoing = request.newBuilder().apply {
            if (scope.crossedOrigin) {
                // Keep transport framing already supplied by OkHttp; drop arbitrary source credentials.
                val safeHeaders = sourceCrossOriginHeaders(request.headers).newBuilder()
                for (name in listOf("Connection", "Accept-Encoding", "Content-Type", "Content-Length", "Transfer-Encoding")) {
                    request.header(name)?.let { safeHeaders.set(name, it) }
                }
                val host = request.url.host.let { if (':' in it) "[$it]" else it }
                val defaultPort = if (request.url.isHttps) 443 else 80
                safeHeaders.set("Host", if (request.url.port == defaultPort) host else "$host:${request.url.port}")
                val matching = cookies.loadForRequest(request.url)
                if (matching.isNotEmpty()) safeHeaders.set("Cookie", matching.joinToString("; ") { "${it.name}=${it.value}" })
                headers(safeHeaders.build())
            } else scope.explicitCookie?.let { header("Cookie", it) }
        }.build()
        return chain.proceed(outgoing)
    }
}

package com.anilili.data.extensions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Request

internal interface NativeBrowserCookieAccess {
    suspend fun set(url: HttpUrl, cookie: Cookie)
    fun info(url: HttpUrl): List<String>
}

/** Bounded per-view reconciliation with the existing encrypted package/profile cookie owner.
 * Never reads the application's browser jar or infers missing cookie scope from a Cookie header.
 */
internal class NativeBrowserCookieBridge(private val context: NativePrivateAccess, private val access: NativeBrowserCookieAccess,
    private val preferHttpAtStart: Boolean = false) {
    private val jar = NativeSourceCookies(context)
    private val lock = Mutex()
    private var initial: List<Cookie>? = null
    private var initialHost: String? = null
    private val seededOrigins = mutableSetOf<String>()
    private val probes = linkedSetOf<HttpUrl>()
    private val seen = linkedSetOf<HttpUrl>()
    private fun key(cookie: Cookie) = listOf(cookie.name, cookie.domain, cookie.path)
    private fun matchesHost(cookie: Cookie, host: String) = host == cookie.domain || !cookie.hostOnly && host.endsWith(".${cookie.domain}")
    private fun safe(url: HttpUrl): HttpUrl {
        requireSourceUrl(url)
        return url.newBuilder().query(null).fragment(null).build()
    }
    private fun parsed(url: HttpUrl): List<Cookie> {
        val values = access.info(url)
        require(values.size <= 128 && values.all { it.length in 1..4096 } && values.sumOf { it.toByteArray(Charsets.UTF_8).size } <= 32768)
        return values.mapNotNull { raw ->
            require(raw.length in 1..4096)
            // Native HTTP has no browser top-level partition key. Do not widen CHIPS cookies.
            if (raw.split(';').drop(1).any { it.trim().substringBefore('=').equals("partitioned", ignoreCase = true) }) null
            else requireNotNull(Cookie.parse(url, raw)) { "Invalid private browser cookie metadata" }
        }.also { require(it.all { cookie -> cookie.matches(url) }) }
    }

    suspend fun beforeRequest(request: Request, relevant: Boolean = false) = lock.withLock {
        context.requireCurrent()
        val url = safe(request.url)
        val baseline = initial ?: withContext(Dispatchers.IO) { jar.browserSnapshot() }.also { initial = it; initialHost = url.host }
        if (relevant || url.host == initialHost || baseline.any { matchesHost(it, url.host) }) {
            seen.remove(url); seen.add(url)
            if (seen.size > 64) seen.remove(seen.first())
        }
        val origin = url.newBuilder().encodedPath("/").build().toString()
        if (origin in seededOrigins) return@withLock
        // Unrelated advertising origins do not consume the native cookie store or seed budget.
        if (url.host != initialHost && baseline.none { matchesHost(it, url.host) } && !relevant) return@withLock
        require(seededOrigins.size < 16) { "Private browser origin limit" }
        val current = withContext(Dispatchers.IO) { jar.browserSnapshot() }.filter { matchesHost(it, url.host) }
        val original = baseline.associateBy(::key)
        val browser = parsed(url).associateBy(::key)
        val active = current.filter { it.expiresAt > System.currentTimeMillis() }
        if (preferHttpAtStart) {
            // A persistent settings browser must not resurrect a logged-out or rotated HTTP login.
            val wanted = active.map(::key).toSet()
            browser.filterKeys { it !in wanted }.values.forEach { cookie ->
                val expired = Cookie.Builder().name(cookie.name).value("").path(cookie.path).expiresAt(0).apply {
                    if (cookie.hostOnly) hostOnlyDomain(cookie.domain) else domain(cookie.domain)
                    if (cookie.secure) secure()
                    if (cookie.httpOnly) httpOnly()
                }.build()
                access.set(url, expired)
            }
        }
        active.forEach { cookie ->
            // A browser login wins over its original seed; a newer HTTP refresh wins over both.
            if (preferHttpAtStart || key(cookie) !in browser || cookie.toString() != original[key(cookie)]?.toString()) access.set(url, cookie)
            if (probes.size < 128) probes += safe(url.newBuilder().encodedPath(cookie.path).build())
        }
        seededOrigins += origin
        context.requireCurrent()
    }

    suspend fun finish() = lock.withLock {
        val baseline = initial ?: return@withLock
        // The host has stopped/destroyed the view before taking the final metadata snapshot.
        for (url in probes + seen) {
            context.requireCurrent()
            val observed = parsed(url)
            withContext(Dispatchers.IO) { jar.mergeBrowser(url, baseline.filter { it.matches(url) }, observed) }
        }
    }
    override fun toString() = "NativeBrowserCookieBridge"
}

package com.anilili.data.extensions

import android.content.Context
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.CookieManagerCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.anilili.data.device.hasConservativeMemoryBudget
import com.lagradost.cloudstream3.PluginBrowserFactory
import com.lagradost.cloudstream3.PluginBrowserSession
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Request

/** SDK browser only. Native code still has app permissions; this routes the managed helper. */
internal class NativeSourceBrowserFactory(private val owner: NativePrivateAccess,
    private val settingsDirectory: Boolean = false) : PluginBrowserFactory {
    override suspend fun open(context: Context, request: Request): PluginBrowserSession {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(context.applicationContext === owner)
        owner.requireCurrent(); requireSourceUrl(request.url)
        val store: ProfileStore?
        val name: String?
        if (settingsDirectory) {
            requireNativeSettingsBrowser(context)
            check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) { "Private browser cookie metadata is unavailable" }
            // NativeSettingsActivity configured this profile/package directory before SDK load.
            store = null; name = null
        } else {
            check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) { "Private browser profiles are unavailable" }
            check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) { "Private browser cookie metadata is unavailable" }
            store = ProfileStore.getInstance()
            name = synchronized(active) {
                val owned = store.allProfileNames.filter { PROFILE.matches(it) }
                require(owned.size <= 32) { "Private browser cache needs recovery" }
                owned.filterNot { it in active }.forEach { try { store.deleteProfile(it) } catch (_: IllegalStateException) { } }
                require(store.allProfileNames.count { PROFILE.matches(it) } < 16) { "Private browser cache needs recovery" }
                require(active.size < if (hasConservativeMemoryBudget(context)) 1 else 4) { "Private browser concurrency limit" }
                "anilife_sdk_${UUID.randomUUID()}".also { active += it }
            }
        }
        var created: WebView? = null
        var published = false
        try {
            val browserView = WebView(context).also { created = it }
            if (name != null) WebViewCompat.setProfile(browserView, name)
            val manager = if (name == null) CookieManager.getInstance() else WebViewCompat.getProfile(browserView).cookieManager
            browserView.settings.allowFileAccess = false; browserView.settings.allowContentAccess = false
            val bridge = NativeBrowserCookieBridge(owner, nativeBrowserCookieAccess(owner, manager))
            bridge.beforeRequest(request, relevant = true)
            owner.requireCurrent(); currentCoroutineContext().ensureActive()
            val result = object : PluginBrowserSession {
                private val closed = AtomicBoolean(false)
                override val view = browserView
                override suspend fun beforeRequest(request: Request, relevant: Boolean) = bridge.beforeRequest(request, relevant)
                override suspend fun close() = withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (!closed.compareAndSet(false, true)) return@withContext
                    try { try { view.stopLoading() } finally { view.destroy() } }
                    finally {
                        try { withTimeout(3000) { bridge.finish() } }
                        finally { retire(store, name) }
                    }
                }
            }
            published = true
            return result
        } finally {
            if (!published) {
                try { created?.destroy() } finally { retire(store, name) }
            }
        }
    }
    private fun retire(store: ProfileStore?, name: String?) {
        if (store == null || name == null) return
        try { if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) try { store.deleteProfile(name) } catch (_: IllegalStateException) { } }
        finally { synchronized(active) { active.remove(name) } }
    }
    override fun toString() = "NativeSourceBrowserFactory"
    private companion object {
        val active = mutableSetOf<String>()
        val PROFILE = Regex("anilife_sdk_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

internal fun nativeBrowserCookieAccess(owner: NativePrivateAccess, manager: CookieManager): NativeBrowserCookieAccess =
    object : NativeBrowserCookieAccess {
        override suspend fun set(url: HttpUrl, cookie: Cookie) = withContext(Dispatchers.Main.immediate) {
            owner.requireCurrent()
            withTimeout(2000) { suspendCancellableCoroutine<Unit> { continuation ->
                manager.setCookie(url.toString(), cookie.toString()) { saved ->
                    if (continuation.isActive) {
                        if (saved) continuation.resume(Unit) else continuation.resumeWith(Result.failure(IllegalStateException("Private browser cookie was refused")))
                    }
                }
            } }
        }
        override fun info(url: HttpUrl): List<String> {
            owner.requireCurrent()
            check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
            return CookieManagerCompat.getCookieInfo(manager, url.toString())
        }
    }

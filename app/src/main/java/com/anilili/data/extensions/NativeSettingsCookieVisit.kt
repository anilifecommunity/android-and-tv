package com.anilili.data.extensions

import android.content.Context
import android.os.Looper
import android.webkit.CookieManager
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Known provider login paths only; custom native code remains trusted app code. */
internal class NativeSettingsCookieVisit(private val owner: NativePrivateAccess, private val access: NativeBrowserCookieAccess) {
    suspend fun <T> run(mainUrl: String?, action: suspend () -> T): T {
        val url = mainUrl?.toHttpUrlOrNull()?.newBuilder()?.query(null)?.fragment(null)?.build()
            ?.takeIf { runCatching { requireSourceUrl(it) }.isSuccess }
        if (url == null) return action()
        val bridge = NativeBrowserCookieBridge(owner, access, preferHttpAtStart = true)
        bridge.beforeRequest(Request.Builder().url(url).build(), relevant = true)
        var failure: Throwable? = null
        try { return action() }
        catch (error: Throwable) { failure = error; throw error }
        finally { withContext(NonCancellable + Dispatchers.Main.immediate) {
            val original = failure
            try { withTimeout(3000) { bridge.finish() } }
            catch (cleanup: Throwable) { if (original == null) throw cleanup else original.addSuppressed(cleanup) }
        } }
    }
}

internal fun nativeSettingsCookieVisit(context: Context, owner: NativePrivateAccess): NativeSettingsCookieVisit? {
    check(Looper.myLooper() == Looper.getMainLooper() && context.applicationContext === owner)
    requireNativeSettingsBrowser(context)
    owner.requireCurrent()
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return null
    return NativeSettingsCookieVisit(owner, nativeBrowserCookieAccess(owner, CookieManager.getInstance()))
}

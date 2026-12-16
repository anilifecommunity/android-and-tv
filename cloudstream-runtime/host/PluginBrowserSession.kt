package com.lagradost.cloudstream3

import android.content.Context
import android.webkit.WebView
import okhttp3.Request

/** The app supplies browser storage and cookie ownership; the SDK owns the awaited view lifetime. */
interface PluginBrowserSession {
    val view: WebView
    suspend fun beforeRequest(request: Request, relevant: Boolean = false) {}
    suspend fun close()
}

fun interface PluginBrowserFactory {
    suspend fun open(context: Context, request: Request): PluginBrowserSession
}

internal suspend fun ownedPluginBrowser(context: Context, request: Request): PluginBrowserSession {
    val binding = PluginSdkBinding.current()
    if (binding != null) {
        check(context.applicationContext === binding.context) { "Native browser context changed" }
        return binding.openBrowser(context, request)
    }
    // Library-only callers retain the original API. Product native calls always have a binding.
    return object : PluginBrowserSession {
        override val view = WebView(context)
        override suspend fun close() = view.destroy()
    }
}

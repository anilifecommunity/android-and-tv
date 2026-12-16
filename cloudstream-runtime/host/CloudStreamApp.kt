@file:OptIn(com.lagradost.cloudstream3.Prerelease::class, com.lagradost.cloudstream3.UnsafeSSL::class)

package com.lagradost.cloudstream3

import android.content.Context
import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Process
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.Closeable
import okhttp3.Request

/**
 * Clean-room stand-in for CloudStream's app-module `CloudStreamApp`.
 *
 * The bundled CloudStream *library* doesn't ship it, but newer `.cs3` plugins
 * reference `com.lagradost.cloudstream3.CloudStreamApp` for the global app
 * context + a key/value settings store (e.g. AnimePahe reads/writes its server
 * preference). Without it those plugins throw `NoClassDefFoundError` on load and
 * never install. We expose the small Companion surface they use, backed by a
 * SharedPreferences so settings persist.
 *
 * Plugins call the Companion instance methods (Kotlin generates
 * `CloudStreamApp.Companion` + `CloudStreamApp$Companion.<method>`), so these
 * stay as plain companion funcs (no @JvmStatic) to match that shape.
 */
class CloudStreamApp {
    companion object {
        @Volatile
        private var appContext: Context? = null
        private val sourceContext = Mutex()
        private val pluginParser = app.responseParser

        /** Set once at startup (see PluginHost) before any plugin loads. */
        fun setContext(context: Context) {
            if (requireMatchingPluginContext(context.applicationContext)) return
            appContext = context.applicationContext
        }

        fun getContext(): Context? = currentPluginContext() ?: appContext

        /** Call before constructor/static initialization; retire before releasing the loader. */
        fun bindPluginRegistrations(loader: ClassLoader, token: String): Closeable = PluginRegistrations.bind(loader, token)

        suspend fun createPluginBrowser(context: Context, request: Request): PluginBrowserSession = ownedPluginBrowser(context, request)

        /**
         * SDK globals permit one bound native call at a time. The caller supplies the approved
         * profile/package context and rechecks installation authority before publishing results.
         * This restores context on cancellation/failure; it does not sandbox trusted native code
         * or make a plain application context suitable for production credential storage.
         */
        suspend fun <T> withPluginContext(context: Context, action: suspend () -> T): T {
            val client = OkHttpClient()
            try { return withPluginNetwork(context, client, action) }
            finally { client.dispatcher.cancelAll(); client.connectionPool.evictAll() }
        }

        /** Client must belong exclusively to the approved source/profile, never an app account. */
        suspend fun <T> withPluginNetwork(context: Context, client: OkHttpClient, action: suspend () -> T): T =
            ownedNetwork(context, client, false, null, action)

        suspend fun <T> withPluginBrowserNetwork(context: Context, client: OkHttpClient, browser: PluginBrowserFactory, action: suspend () -> T): T =
            ownedNetwork(context, client, false, browser, action)

        /** Only this fresh private process can bind raw View/Dialog/thread callbacks to an owner. */
        suspend fun <T> withSettingsPluginNetwork(context: Context, client: OkHttpClient, action: suspend () -> T): T {
            requireSettingsProcess(context)
            return ownedNetwork(context, client, true, null, action)
        }

        suspend fun <T> withSettingsPluginBrowserNetwork(context: Context, client: OkHttpClient, browser: PluginBrowserFactory, action: suspend () -> T): T {
            requireSettingsProcess(context)
            return ownedNetwork(context, client, true, browser, action)
        }

        private fun requireSettingsProcess(context: Context) {
            val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else
                (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
                    ?.singleOrNull { it.pid == Process.myPid() }?.processName
            check(process == "${context.packageName}:native_settings") { "Native settings need a dedicated process" }
        }

        private suspend fun <T> ownedNetwork(context: Context, client: OkHttpClient, settings: Boolean,
            browser: PluginBrowserFactory?, action: suspend () -> T): T = sourceContext.withLock {
            val bound = context.applicationContext
            val requests = ScopedPluginRequests(client, pluginParser)
            val binding = PluginSdkBinding(bound, requests, browser)
            var failure: Throwable? = null
            try {
                if (settings) PluginSdkBinding.bindSettings(binding)
                withContext(binding) { action() }
            } catch (error: Throwable) { failure = error; throw error }
            finally {
                binding.retire()
                try { binding.drainBrowsers() }
                catch (cleanup: Throwable) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
            }
        }

        // Storage is delegated to DataStore so the value written here round-trips
        // with the plugins' inlined getKey (which reads via DataStore too).
        fun setKey(path: String, value: Any?) =
            com.lagradost.cloudstream3.utils.DataStore.setKey(path, value)

        fun <T> getKey(path: String): T? = getKey(path, null)

        @Suppress("UNCHECKED_CAST")
        fun <T> getKey(path: String, defVal: T?): T? =
            (com.lagradost.cloudstream3.utils.DataStore.getKey(path, Any::class.java) as? T)
                ?: defVal

        fun removeKey(path: String) {
            getContext()?.let {
                com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs(it)
                    .edit().remove(path).apply()
            }
        }
    }
}

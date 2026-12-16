package com.anilili.data.extensions

import android.content.Context
import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Process
import android.webkit.WebView
import androidx.webkit.ProcessGlobalConfig
import androidx.webkit.WebViewFeature

internal class NativeSettingsBrowserUnavailable : IllegalStateException("Private source browser storage is unavailable")
@Volatile private var configuredDomain: String? = null

/** Configure before any SDK/native constructor can touch android.webkit in this fresh process.
 * Separate profile/package directories prevent sharing the app login/player browser's cookie jar.
 * This is browser storage routing, not a native-code sandbox or a cookie-import mechanism.
 */
internal fun configureNativeSettingsBrowser(context: Context, domain: String) {
    val suffix = nativeSettingsBrowserSuffix(domain)
    if (Build.VERSION.SDK_INT >= 28) {
        WebView.setDataDirectorySuffix(suffix)
    } else if (WebViewFeature.isStartupFeatureSupported(context, WebViewFeature.STARTUP_FEATURE_SET_DATA_DIRECTORY_SUFFIX)) {
        ProcessGlobalConfig.apply(ProcessGlobalConfig().setDataDirectorySuffix(context, suffix))
    } else throw NativeSettingsBrowserUnavailable()
    configuredDomain = domain
}

internal fun nativeSettingsBrowserSuffix(domain: String): String {
    require(EXTENSION_HASH.matches(domain))
    return "anilife_native_$domain"
}

internal fun requireNativeSettingsBrowser(context: Context) {
    val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
            ?.singleOrNull { it.pid == Process.myPid() }?.processName
    check(process == "${context.packageName}:native_settings" && configuredDomain != null) {
        "Private source browser storage was not configured"
    }
}

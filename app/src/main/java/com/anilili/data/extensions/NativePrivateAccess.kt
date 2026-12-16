package com.anilili.data.extensions

import android.content.SharedPreferences
import java.io.Closeable

/** The existing private owner, or a checked remote view of it; never another preference store. */
internal interface NativePrivateAccess {
    val cookieSession: String get() = NativeSourceCookies.PROCESS_SESSION
    fun runtimePreferences(name: String): SharedPreferences
    fun requireCurrent()
    fun onClose(resource: Closeable)
    fun release(resource: Closeable)
}

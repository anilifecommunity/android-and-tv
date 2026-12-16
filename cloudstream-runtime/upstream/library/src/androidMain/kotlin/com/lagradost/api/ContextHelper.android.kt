package com.lagradost.api

import android.content.Context
import java.lang.ref.WeakReference
import com.lagradost.cloudstream3.currentPluginContext
import com.lagradost.cloudstream3.requireMatchingPluginContext

private var defaultContext: WeakReference<Context>? = null
var ctx: WeakReference<Context>?
    get() = currentPluginContext()?.let(::WeakReference) ?: defaultContext
    set(value) { if (!requireMatchingPluginContext(value?.get())) defaultContext = value }

/**
 * Helper function for Android specific context. Not usable in JVM.
 * Do not use this unless absolutely necessary.
 */
actual fun getContext(): Any? {
    return ctx?.get()
}

actual fun setContext(context: WeakReference<Any>) {
    val actualContext = context.get() as? Context
    if (actualContext != null) {
        ctx = WeakReference(actualContext)
    }
}

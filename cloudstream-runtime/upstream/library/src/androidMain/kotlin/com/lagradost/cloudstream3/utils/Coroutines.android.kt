package com.lagradost.cloudstream3.utils

import android.os.Handler
import android.os.Looper
import androidx.annotation.AnyThread
import androidx.annotation.MainThread

@AnyThread
actual fun runOnMainThreadNative(@MainThread work: () -> Unit) {
    val mainLooper = Looper.getMainLooper()
    if (Looper.myLooper() == mainLooper) {
        // Do the work directly if we already are on the main thread, no need to enqueue it
        work()
    } else {
        // Otherwise post it to the other main thread
        Handler(mainLooper).post(work)
    }
}

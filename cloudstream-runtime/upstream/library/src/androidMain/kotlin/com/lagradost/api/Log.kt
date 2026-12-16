package com.lagradost.api

import android.util.Log as AndroidLog
import cc.anilife.runtime.RuntimeLogSink

actual object Log {
    actual fun d(tag: String, message: String) {
        RuntimeLogSink.emit(AndroidLog.DEBUG, tag, message)
    }

    actual fun i(tag: String, message: String) {
        RuntimeLogSink.emit(AndroidLog.INFO, tag, message)
    }

    actual fun w(tag: String, message: String) {
        RuntimeLogSink.emit(AndroidLog.WARN, tag, message)
    }

    actual fun e(tag: String, message: String) {
        RuntimeLogSink.emit(AndroidLog.ERROR, tag, message)
    }
}

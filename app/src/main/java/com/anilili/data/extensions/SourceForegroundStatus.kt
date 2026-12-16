package com.anilili.data.extensions

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Visible source windows remain foreground work between individual network calls. */
internal object SourceForegroundStatus {
    private val _windows = MutableStateFlow(0)
    val windows = _windows.asStateFlow()

    fun enter(): AutoCloseable {
        _windows.update { it + 1 }
        val closed = AtomicBoolean(false)
        return AutoCloseable { if (closed.compareAndSet(false, true)) _windows.update { it - 1 } }
    }
}

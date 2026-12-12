package com.anilili.data.reading

import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*

/** A cancelled request stops waiting; the native operation still owns its input until completion. */
internal suspend fun <T> awaitReadingTranslationTask(task: Task<T>, finished: () -> Unit = {}): T = suspendCancellableCoroutine { continuation ->
    val released = AtomicBoolean(false)
    fun release() { if (released.compareAndSet(false, true)) finished() }
    try {
        task.addOnCompleteListener(Executor { it.run() }) { completed ->
            try { release() } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
                return@addOnCompleteListener
            }
            if (continuation.isActive) {
                if (completed.isSuccessful) continuation.resume(completed.result)
                else continuation.resumeWithException(if (completed.isCanceled || completed.exception is CancellationException)
                    ReadingTranslationException("platform_task_cancelled", completed.exception)
                else completed.exception ?: ReadingTranslationException("platform_error"))
            }
        }
    } catch (error: Exception) { release(); if (continuation.isActive) continuation.resumeWithException(error) }
}

internal suspend fun awaitReadingOcrModule(timeoutMillis: Long, pollMillis: Long, available: suspend () -> Boolean) {
    require(timeoutMillis > 0 && pollMillis > 0)
    if (withTimeoutOrNull(timeoutMillis) { while (!available()) delay(pollMillis); true } != true)
        throw ReadingTranslationException("model_download_failed")
}

internal suspend fun awaitReadingTranslationModels(timeoutMillis: Long, download: suspend () -> Unit) {
    require(timeoutMillis > 0)
    if (withTimeoutOrNull(timeoutMillis) { download(); true } != true) throw ReadingTranslationException("model_download_failed")
}

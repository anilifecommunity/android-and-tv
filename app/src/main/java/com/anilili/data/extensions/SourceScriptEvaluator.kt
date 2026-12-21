package com.anilili.data.extensions

import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal class SourceScriptInteractionRequired : IllegalStateException("This script needs a supported source browser interaction")

/** Pure scripts reuse the owned VM. Browser/network operations remain with their existing host. */
internal class SourceScriptEvaluator(private val verifyCurrent: () -> Unit) : Closeable {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "AnilifeSourceScript").apply { isDaemon = true } }
    private val serial = Mutex()
    private val lock = Any()
    private var active: Operation? = null
    @Volatile private var closed = false

    private class Operation(val continuation: CancellableContinuation<String?>) {
        val vm = AtomicReference<QuickJsVm?>()
        val cancelled = AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        fun cancel() { cancelled.set(true); vm.get()?.interrupt() }
    }

    suspend fun evaluate(script: String, timeoutMillis: Int): String? {
        require(timeoutMillis in 1..60_000 && Charsets.UTF_8.newEncoder().canEncode(script)
            && script.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "Source script input limit" }
        return withTimeout(timeoutMillis.toLong()) {
            serial.withLock {
                check(!closed) { "Source script context ended" }; verifyCurrent()
                var operation: Operation? = null
                try {
                    suspendCancellableCoroutine { continuation ->
                        val next = Operation(continuation)
                        operation = next
                        continuation.invokeOnCancellation { next.cancel() }
                        val admitted = synchronized(lock) {
                            if (closed) false else { check(active == null); active = next; true }
                        }
                        if (!admitted) {
                            next.done.complete(Unit)
                            continuation.resumeWithException(IllegalStateException("Source script context ended"))
                        } else try {
                            worker.execute { execute(next, script, timeoutMillis) }
                        } catch (failure: java.util.concurrent.RejectedExecutionException) {
                            synchronized(lock) { if (active === next) active = null }
                            next.done.complete(Unit)
                            continuation.resumeWithException(IllegalStateException("Source script context ended"))
                        }
                    }
                } finally {
                    // The mutex stays held through actual native disposal, including cancellation.
                    withContext(NonCancellable) { operation?.done?.await() }
                }
            }
        }
    }

    private fun execute(operation: Operation, script: String, timeoutMillis: Int) {
        try {
            check(!closed && !operation.cancelled.get()) { "Source script context ended" }; verifyCurrent()
            val vm = QuickJsVm(16 * 1024 * 1024)
            operation.vm.set(vm)
            if (operation.cancelled.get() || closed) { vm.interrupt(); throw SourceWorkCancelled() }
            val started = System.nanoTime()
            vm.begin(script, timeoutMillis)
            while (true) {
                if (operation.cancelled.get() || closed) throw SourceWorkCancelled()
                if ((System.nanoTime() - started) / 1_000_000 >= timeoutMillis) throw QuickJsFailure("timeout")
                verifyCurrent()
                when (val step = vm.step()) {
                    is QuickJsStep.Complete -> {
                        val result = when {
                            step.value == JsonNull -> null
                            step.value is JsonPrimitive && step.value.isString -> step.value.content
                            else -> step.value.toString()
                        }
                        require(result == null || result.toByteArray(Charsets.UTF_8).size <= 1024 * 1024) { "Source script output limit" }
                        verifyCurrent()
                        synchronized(lock) {
                            if (closed || operation.cancelled.get()) throw SourceWorkCancelled()
                            if (operation.continuation.isActive) operation.continuation.resume(result)
                        }
                        return
                    }
                    is QuickJsStep.Pending -> {
                        if (step.requests.isNotEmpty()) throw SourceScriptInteractionRequired()
                        Thread.yield()
                    }
                }
            }
        } catch (failure: Throwable) {
            if (operation.continuation.isActive) operation.continuation.resumeWithException(failure)
        } finally {
            try { operation.vm.getAndSet(null)?.close() }
            finally {
                synchronized(lock) { if (active === operation) active = null }
                operation.done.complete(Unit)
            }
        }
    }

    private fun retire(): Operation? {
        val operation = synchronized(lock) { closed = true; active }
        operation?.cancel()
        worker.shutdown()
        return operation
    }
    override fun close() { retire() }
    suspend fun closeAndJoin() { withContext(NonCancellable) { retire()?.done?.await() } }
}

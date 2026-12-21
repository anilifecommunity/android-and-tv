package com.anilili.data.extensions

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*

/** Monotonic request budget, including queue time. Never persisted or used as account authority. */
internal class SourceOperationBudget(private val deadline: Long) : AbstractCoroutineContextElement(Key) {
    fun remainingMillis() = ((deadline - System.nanoTime()).coerceAtLeast(0L) / 1_000_000L)
    companion object Key : CoroutineContext.Key<SourceOperationBudget>
}

internal suspend fun <T> withSourceOperationTimeout(timeoutMillis: Int, operation: suspend CoroutineScope.() -> T): T =
    withTimeout(timeoutMillis.toLong()) {
        val inherited = currentCoroutineContext()[SourceOperationBudget]?.remainingMillis()
        val remaining = minOf(timeoutMillis.toLong(), inherited ?: timeoutMillis.toLong())
        withContext(SourceOperationBudget(System.nanoTime() + remaining * 1_000_000L), operation)
    }

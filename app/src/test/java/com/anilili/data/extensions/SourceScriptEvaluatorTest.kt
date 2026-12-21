package com.anilili.data.extensions

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Existing host JNI only; no provider scripts, browser or Android/device claim. */
class SourceScriptEvaluatorTest {
    @Test fun valuesUseAnOperationLocalVmAndNeverRunHostIo() = runBlocking<Unit> {
        val evaluator = SourceScriptEvaluator {}
        try {
            assertEquals("日本語😀", evaluator.evaluate("globalThis.privateValue = 7; '日本語😀'", 2000))
            assertEquals("undefined", evaluator.evaluate("typeof privateValue", 2000))
            assertEquals("{\"answer\":42}", evaluator.evaluate("({answer:42})", 2000))
            assertNull(evaluator.evaluate("undefined", 2000))
            assertTrue(runCatching { evaluator.evaluate("__anilifeHost('fetch', {url:'https://source.example/private'})", 2000) }
                .exceptionOrNull() is SourceScriptInteractionRequired)
            assertEquals("42", evaluator.evaluate("42", 2000))
            val failure = runCatching { evaluator.evaluate("throw new Error('private-script-value')", 2000) }.exceptionOrNull()
            assertTrue(failure is QuickJsFailure); assertFalse(failure.toString().contains("private-script-value"))
        } finally { evaluator.closeAndJoin() }
    }

    @Test fun cancellationAndCloseDrainTheActualWorkerBeforeAnotherCallCanRun() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val evaluator = SourceScriptEvaluator { if (checks.incrementAndGet() >= 2) entered.complete(Unit) }
        val running = async(Dispatchers.Default) { evaluator.evaluate("while(true) {}", 60_000) }
        withTimeout(5000) { entered.await() }
        running.cancelAndJoin()
        assertEquals("43", evaluator.evaluate("43", 2000))
        withTimeout(5000) { evaluator.closeAndJoin() }
        assertTrue(runCatching { evaluator.evaluate("44", 2000) }.exceptionOrNull() is IllegalStateException)
        evaluator.closeAndJoin()
    }

    @Test fun closeInterruptsAnOutstandingScriptWithoutWaitingForItsDeadline() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val evaluator = SourceScriptEvaluator { if (checks.incrementAndGet() >= 2) entered.complete(Unit) }
        val running = async(Dispatchers.Default) { runCatching { evaluator.evaluate("while(true) {}", 60_000) } }
        withTimeout(5000) { entered.await(); evaluator.closeAndJoin() }
        assertTrue(running.await().isFailure)
    }

    @Test fun currentContextIsRequiredAfterNativeWorkAndDeadlinesRetireTheVm() = runBlocking<Unit> {
        val checks = AtomicInteger()
        val revoked = AtomicBoolean(false)
        val evaluator = SourceScriptEvaluator {
            if (checks.incrementAndGet() >= 4) revoked.set(true)
            check(!revoked.get()) { "Source context changed" }
        }
        try {
            assertTrue(runCatching { evaluator.evaluate("42", 2000) }.exceptionOrNull() is IllegalStateException)
        } finally { evaluator.closeAndJoin() }
        val timed = SourceScriptEvaluator {}
        try {
            val failure = runCatching { timed.evaluate("while(true) {}", 100) }.exceptionOrNull()
            assertTrue(failure is QuickJsFailure || failure is TimeoutCancellationException)
            assertEquals("42", timed.evaluate("42", 2000))
            assertTrue(runCatching { timed.evaluate("'x'.repeat(1048577)", 2000) }.isFailure)
            assertTrue(runCatching { timed.evaluate("\uD800", 2000) }.isFailure)
        } finally { timed.closeAndJoin() }
    }
}

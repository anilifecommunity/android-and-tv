package com.anilili.playback

import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ExecutionException

class StartupMediaRequestTest {
    @Test fun coldRequestKeepsExactItemsUntilReadiness() = runBlocking<Unit> {
        val ready = CompletableDeferred<Unit>()
        val items = listOf("local://episode-2?position=12345")
        var invoked = false
        val result = startupMediaRequest({ ready.await() }) { invoked = true; Futures.immediateFuture(items) }
        yield()
        assertFalse(invoked); assertFalse(result.isDone)
        ready.complete(Unit); yield()
        assertSame(items, result.get())
    }

    @Test fun cancellationBeforeReadinessDoesNotStartAResume() = runBlocking<Unit> {
        val ready = CompletableDeferred<Unit>()
        var invoked = false
        val result = startupMediaRequest({ ready.await() }) { invoked = true; Futures.immediateFuture(Unit) }
        yield(); result.cancel(false); ready.complete(Unit); yield()
        assertTrue(result.isCancelled); assertFalse(invoked)
    }

    @Test fun failedStartupRejectsWithoutConsumingTheControllerRequest() = runBlocking<Unit> {
        val cause = IOException("Profile unavailable")
        val result = startupMediaRequest<Unit>({ throw cause }) { fail("Request ran"); Futures.immediateFuture(Unit) }
        yield()
        try { result.get(); fail("Failure became success") }
        catch (error: ExecutionException) { assertSame(cause, error.cause) }
    }

    @Test fun controllerCancellationPropagatesToTheDelegatedRequest() = runBlocking<Unit> {
        val delegate = SettableFuture.create<Unit>()
        val result = startupMediaRequest({}) { delegate }
        yield(); result.cancel(false)
        assertTrue(delegate.isCancelled)
    }
}

package com.anilili.data.reading

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

class SourceTileRefinementTest {
    @Test fun movingContinuouslyDoesNotCancelDecodeAndCatchesUpToTheNewestBand() = runBlocking<Unit> {
        val requests = Channel<SourceTileViewport>(Channel.CONFLATED)
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val caughtUp = CompletableDeferred<Unit>()
        val decoded = mutableListOf<Int>()
        val published = mutableListOf<Int>()
        val worker = launch {
            refineSourceViewports(requests,
                wanted = { listOf(SourceTileBounds(0, it.top.toInt(), 10, it.top.toInt() + 10, 1)) },
                refine = {
                    if (decoded.isEmpty()) { started.complete(Unit); gate.await() }
                    decoded += it.top
                }, publish = { view, _ ->
                    published += view.top.toInt()
                    if (view.top == 500.0 && decoded.contains(500)) caughtUp.complete(Unit)
                })
        }
        try {
            requests.send(SourceTileViewport(1000, 2000, 500, 500, 1.0))
            withTimeout(5000) { started.await() }
            for (top in 10..500 step 10) requests.trySend(SourceTileViewport(1000, 2000, 500, 500, 1.0, top = top.toDouble()))
            assertFalse(gate.isCompleted); assertTrue(worker.isActive)
            gate.complete(Unit)
            withTimeout(5000) { caughtUp.await() }
            assertEquals(listOf(0, 500), decoded)
            assertEquals(500, published.last())
        } finally { gate.complete(Unit); requests.close(); worker.cancelAndJoin() }
    }
}

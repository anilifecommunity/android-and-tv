package com.anilili.data.extensions

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SourceBackgroundWindowTest {
    @Test fun foregroundWindowsAreCountedAndCloseIsIdempotent() {
        val before = SourceForegroundStatus.windows.value
        val first = SourceForegroundStatus.enter()
        val second = SourceForegroundStatus.enter()
        try {
            assertEquals(before + 2, SourceForegroundStatus.windows.value)
            first.close(); first.close()
            assertEquals(before + 1, SourceForegroundStatus.windows.value)
        } finally { first.close(); second.close() }
        assertEquals(before, SourceForegroundStatus.windows.value)
    }
    @Test fun adaptedUpdaterMatchesItsPinnedReceipt() {
        val entry = kotlinx.serialization.json.Json.parseToJsonElement(java.io.File("src/main/assets/extensions/PREDECESSOR.json").readText())
            .jsonObject.getValue("updatePorts").jsonArray.single().jsonObject
        assertEquals("d1f468469730d1ee54b74dfaace663e2224c6845dc143e493ea04003240a1508", entry.getValue("originalSha256").jsonPrimitive.content)
        assertEquals(entry.getValue("adaptedSha256").jsonPrimitive.content,
            extensionSha256(java.io.File("../" + entry.getValue("target").jsonPrimitive.content).readBytes()))
    }

    @Test(timeout = 10_000) fun existingForegroundWorkSkipsThePassAndNewForegroundWorkJoinsItsCancellation() = runBlocking<Unit> {
        val busy = MutableStateFlow(true)
        assertFalse(sourceBackgroundWindow(busy) { fail("Busy work must not start") })
        busy.value = false
        val started = CompletableDeferred<Unit>()
        var closed = false
        val pass = async { sourceBackgroundWindow(busy) {
            try { started.complete(Unit); awaitCancellation() } finally { closed = true }
        } }
        started.await(); busy.value = true
        assertFalse(withTimeout(2000) { pass.await() })
        assertTrue(closed)
        busy.value = false
        assertTrue(sourceBackgroundWindow(busy) {})
    }

    @Test(timeout = 10_000) fun externalCancellationAndFailuresRemainFailures() = runBlocking<Unit> {
        val busy = MutableStateFlow(false)
        try { sourceBackgroundWindow(busy) { error("synthetic failure") }; fail("Failure swallowed") }
        catch (_: IllegalStateException) { }
        val started = CompletableDeferred<Unit>()
        val pass = async { sourceBackgroundWindow(busy) { started.complete(Unit); awaitCancellation() } }
        started.await(); pass.cancelAndJoin()
        assertTrue(pass.isCancelled)
    }
}

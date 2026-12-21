package com.anilili.data.settings

import com.anilili.data.extensions.MAX_EXTENSION_INTEGER
import org.junit.Assert.*
import org.junit.Test

class CompiledSourceChoicesTest {
    private val owner = "a".repeat(64)
    private val other = "b".repeat(64)

    @Test fun defaultsRemovalRestoreAndNoOpKeepMonotonicOriginalOwnerLifecycle() {
        val defaults = requireNotNull(decodeCompiledSourceChoices(null))
        assertEquals(CompiledSourceChoice(), defaults.choice(owner))
        val removed = defaults.change(owner, false, 1)
        assertEquals(CompiledSourceChoice(false, 2), requireNotNull(decodeCompiledSourceChoices(encodeCompiledSourceChoices(removed))).choice(owner))
        assertEquals(CompiledSourceChoice(), removed.choice(other))
        assertSame(removed, removed.change(owner, false, 2))
        val restored = removed.change(owner, true, 2)
        assertEquals(CompiledSourceChoice(true, 3), restored.choice(owner))
        assertTrue(runCatching { restored.change(owner, false, 2) }.isFailure)
        assertEquals(CompiledSourceChoice(false, 2), removed.choice(owner))
        val ceiling = CompiledSourceChoices(mapOf(owner to CompiledSourceChoice(true, MAX_EXTENSION_INTEGER)))
        assertTrue(runCatching { ceiling.change(owner, false, MAX_EXTENSION_INTEGER) }.isFailure)
    }

    @Test fun corruptChoicesNeverTurnIntoDefaultEnabledSources() {
        val valid = "$owner:0:2"
        for (invalid in listOf("unknown:0:2", "$owner:yes:2", "$owner:0:0", "$owner:0:-1", "$owner:0:02",
            "$owner:0:9007199254740992", "$valid,$valid", "$valid,", " $valid", "x".repeat(4096 * 96 + 1))) {
            assertNull(invalid.take(90), decodeCompiledSourceChoices(invalid))
        }
    }

    @Test fun snapshotsAreImmutableAndEncodingIsIndependentOfInputOrder() {
        val input = linkedMapOf(other to CompiledSourceChoice(false, 4), owner to CompiledSourceChoice(false, 2))
        val choices = CompiledSourceChoices(input)
        input.clear()
        assertEquals("$owner:0:2,$other:0:4", encodeCompiledSourceChoices(choices))
        assertEquals(choices, decodeCompiledSourceChoices(encodeCompiledSourceChoices(choices)))
        assertTrue(runCatching { (choices.entries as MutableMap<String, CompiledSourceChoice>).clear() }.isFailure)
        assertEquals(2, choices.entries.size)
    }
}

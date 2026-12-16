package com.anilili.ui.components

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CopyFeedbackStateTest {
    @Test fun acknowledgementLastsForTheAccessibilityAdjustedInterval() = runTest {
        val state = CopyFeedbackState(this)
        assertFalse(state.copied)
        state.acknowledge(8_000)
        assertTrue(state.copied)
        advanceTimeBy(7_999); runCurrent()
        assertTrue(state.copied)
        advanceTimeBy(1); runCurrent()
        assertFalse(state.copied)
    }

    @Test fun repeatedCopyRestartsTheIntervalInsteadOfUsingThePreviousDeadline() = runTest {
        val state = CopyFeedbackState(this)
        state.acknowledge(2_000)
        advanceTimeBy(1_500)
        state.acknowledge(2_000)
        advanceTimeBy(500); runCurrent()
        assertTrue(state.copied)
        advanceTimeBy(1_499); runCurrent()
        assertTrue(state.copied)
        advanceTimeBy(1); runCurrent()
        assertFalse(state.copied)
    }

    @Test fun leavingTheCodeClearsFeedbackAndCancelsItsOldDeadline() = runTest {
        val state = CopyFeedbackState(this)
        state.acknowledge(2_000)
        advanceTimeBy(500)
        state.clear()
        assertFalse(state.copied)
        state.acknowledge(8_000)
        advanceTimeBy(1_500); runCurrent()
        assertTrue(state.copied)
        state.clear()
        advanceTimeBy(8_000); runCurrent()
        assertFalse(state.copied)
    }
}

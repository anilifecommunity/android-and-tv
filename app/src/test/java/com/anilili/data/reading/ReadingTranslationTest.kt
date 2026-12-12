package com.anilili.data.reading

import com.google.android.gms.tasks.TaskCompletionSource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReadingTranslationTest {
    @Test fun pinnedScriptsNormalizeLanguageTagsWithoutGuessingUnsupportedWritingSystems() {
        for ((language, expected) in mapOf("ja-JP" to ReadingOcrScript.JAPANESE, "zh_CN" to ReadingOcrScript.CHINESE,
            "ko" to ReadingOcrScript.KOREAN, "hi" to ReadingOcrScript.DEVANAGARI, "es" to ReadingOcrScript.LATIN, " EN " to ReadingOcrScript.LATIN))
            assertEquals(expected, ReadingOcrLanguages.script(language))
        for (language in listOf("ar", "ru", "", "invalid")) {
            try { ReadingOcrLanguages.script(language); fail("Unsupported script") }
            catch (error: ReadingTranslationException) { assertEquals("unsupported_source_language", error.code) }
        }
    }

    @Test fun normalizedBoundsFollowTheActualSourceCropAndRejectNonFiniteOrUnorderedCoordinates() {
        assertEquals(ReadingTextBounds(0.15, 0.425, 0.35, 0.475), readingOcrBounds(10, 20, 50, 60, 100, 80,
            SourceContentRect(100, 800, 600, 1000), 1000, 2000))
        assertEquals(ReadingTextBounds(0.1, 0.4, 0.6, 0.5), readingOcrBounds(-10, -5, 300, 300, 100, 80,
            SourceContentRect(100, 800, 600, 1000), 1000, 2000))
        for (bounds in listOf(listOf(Double.NaN, 0.0, 1.0, 1.0), listOf(0.5, 0.0, 0.4, 1.0), listOf(-0.1, 0.0, 1.0, 1.0)))
            try { ReadingTextBounds(bounds[0], bounds[1], bounds[2], bounds[3]); fail("Invalid bounds") } catch (_: IllegalArgumentException) { }
        val region = ReadingOcrRegion("Text", ReadingTextBounds(0.0, 0.0, 1.0, 1.0))
        val input = mutableListOf(region); val result = ReadingPageOcrResult(100, 200, input); input.clear()
        assertEquals(listOf(region), result.regions)
        try { ReadingPageOcrResult(100, 200, List(513) { region }); fail("Unbounded OCR") } catch (_: IllegalArgumentException) { }
        try { ReadingOcrRegion("\uD800", region.bounds); fail("Malformed text") } catch (_: IllegalArgumentException) { }
    }

    @Test fun onlineReadinessNeedsOcrAndOfflineReadinessNeedsBothLanguageModels() {
        for (ocr in listOf(false, true)) for (source in listOf(false, true)) for (target in listOf(false, true)) {
            val state = ReadingTranslationModelStatus(ocr, source, target)
            assertEquals(ocr, state.ready(ReadingTranslationEngine.ONLINE))
            assertEquals(ocr && source && target, state.ready(ReadingTranslationEngine.OFFLINE))
            assertEquals(!ocr, state.requiresConsent(ReadingTranslationEngine.ONLINE))
            assertEquals(!(ocr && source && target), state.requiresConsent(ReadingTranslationEngine.OFFLINE))
        }
    }

    @Test fun cancellationRetainsNativeInputUntilActualTaskCompletionAndLateResultsCannotResumeTheRequest() = runBlocking<Unit> {
        val task = TaskCompletionSource<String>()
        var released = 0
        val request = async(start = CoroutineStart.UNDISPATCHED) { awaitReadingTranslationTask(task.task) { released++ } }
        request.cancelAndJoin(); assertEquals(0, released)
        task.setResult("late"); assertEquals(1, released); assertTrue(request.isCancelled)
        val finished = TaskCompletionSource<String>(); finished.setResult("ready")
        assertEquals("ready", awaitReadingTranslationTask(finished.task) { released++ }); assertEquals(2, released)
    }

    @Test fun aPlatformCancellationIsAnOperationFailureWhileTheCallersOwnCancellationStaysCancellation() = runBlocking<Unit> {
        val task = TaskCompletionSource<String>(); task.setException(CancellationException("platform"))
        var released = 0
        try { awaitReadingTranslationTask(task.task) { released++ }; fail("Platform cancellation succeeded") }
        catch (error: ReadingTranslationException) { assertEquals("platform_task_cancelled", error.code) }
        assertEquals(1, released)
        val failure = IllegalArgumentException("fixture"); val failed = TaskCompletionSource<String>(); failed.setException(failure)
        try { awaitReadingTranslationTask(failed.task); fail("Failure succeeded") } catch (error: IllegalArgumentException) {
            assertEquals(failure.message, error.message)
            // Stack recovery may copy the exception; the original must remain in its cause chain.
            assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        }
    }

    @Test fun onlyOwnedDeadlinesBecomeModelErrorsAndNestedTimeoutsStayCancellation() = runBlocking<Unit> {
        try { awaitReadingOcrModule(5, 1) { false }; fail("Missing module succeeded") }
        catch (error: ReadingTranslationException) { assertEquals("model_download_failed", error.code) }
        try { awaitReadingTranslationModels(5) { awaitCancellation() }; fail("Unfinished model download succeeded") }
        catch (error: ReadingTranslationException) { assertEquals("model_download_failed", error.code) }
        try { awaitReadingOcrModule(500, 1) { withTimeout(1) { delay(1000); true } }; fail("Nested timeout swallowed") }
        catch (_: TimeoutCancellationException) { }
        try { awaitReadingTranslationModels(500) { withTimeout(1) { delay(1000) } }; fail("Nested timeout swallowed") }
        catch (_: TimeoutCancellationException) { }
        var count = 0; awaitReadingOcrModule(500, 1) { ++count == 3 }; assertEquals(3, count)
    }
}

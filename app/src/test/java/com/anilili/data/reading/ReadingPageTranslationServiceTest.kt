package com.anilili.data.reading

import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ReadingPageTranslationServiceTest {
    @Test fun keysRejectLocatorsAndInvalidLanguageOrCropMetadata() {
        for (invalid in listOf("https://example.test/page", "private-file")) {
            try { key().copy(pageId = invalid); fail("Locator used as translation identity") } catch (_: IllegalArgumentException) { }
        }
        for (invalid in listOf("", "EN", "a".repeat(33), "ja/secret")) {
            try { key().copy(source = invalid); fail("Invalid language") } catch (_: IllegalArgumentException) { }
        }
        try { key(crop = SourceContentRect(0, 0, 100001, 1)); fail("Unbounded crop") } catch (_: IllegalArgumentException) { }
    }
    private fun key(page: Int = 0, target: String = "en", engine: ReadingTranslationEngine = ReadingTranslationEngine.OFFLINE,
        provider: ReadingOnlineTranslationProvider = ReadingOnlineTranslationProvider.GOOGLE, crop: SourceContentRect? = null) =
        ReadingPageTranslationKey("image-sha256-" + page.toString(16).padStart(64, '0'), "ja", target, engine, provider, crop)
    private fun ocr(text: String = "日本語") = ReadingPageOcrResult(1600, 2400,
        listOf(ReadingOcrRegion(text, ReadingTextBounds(.1, .2, .5, .3))))

    @Test fun coalescesRequestsAndCachesOriginalGeometryWithNoImageLocatorInTheTranslationInput() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val service = ReadingPageTranslationService(workers); val gate = CompletableDeferred<Unit>()
        var recognitions = 0; var translations = 0
        try {
            suspend fun request() = service.translate(key(), recognize = { recognitions++; gate.await(); ocr() },
                translate = { texts -> translations++; assertEquals(listOf("日本語"), texts); listOf("English output") }, verify = {})
            val first = async(start = CoroutineStart.UNDISPATCHED) { request() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { request() }
            assertEquals(1, recognitions); gate.complete(Unit)
            val result = first.await()!!
            assertSame(result, second.await()); assertSame(result, request()); assertEquals(1, translations)
            assertEquals(1600, result.width); assertEquals(2400, result.height)
            assertEquals(ReadingTextBounds(.1, .2, .5, .3), result.regions.single().bounds)
            assertEquals("日本語", result.regions.single().original); assertEquals("English output", result.regions.single().translated)
            assertFalse(result.toString().contains("日本語")); assertFalse(result.regions.single().toString().contains("English output"))
        } finally { service.close(); workers.cancel() }
    }

    @Test fun emptyRecognitionNeverTranslatesAndCountMismatchCannotPoisonRetry() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        try {
            val empty = service.translate(key(), { ReadingPageOcrResult(100, 100, emptyList()) }, { error("Empty OCR translated") }, {})!!
            assertTrue(empty.regions.isEmpty())
            try { service.translate(key(1), { ocr() }, { emptyList() }, {}); fail("Mismatched regions cached") }
            catch (error: ReadingTranslationException) { assertEquals("translation_result_mismatch", error.code) }
            assertEquals("retry", service.translate(key(1), { ocr() }, { listOf("retry") }, {})!!.regions.single().translated)
        } finally { service.close(); workers.cancel() }
    }

    @Test fun cacheKeysSeparatePageLanguageEngineProviderAndCropButIgnoreOfflineProvider() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        var calls = 0
        try {
            suspend fun request(k: ReadingPageTranslationKey) = service.translate(k, { calls++; ocr() }, { listOf("Text") }, {})
            val first = request(key())
            assertSame(first, request(key(provider = ReadingOnlineTranslationProvider.GEMINI))); assertEquals(1, calls)
            request(key(1)); request(key(target = "fr")); request(key().copy(source = "ko"))
            request(key(engine = ReadingTranslationEngine.ONLINE))
            request(key(engine = ReadingTranslationEngine.ONLINE, provider = ReadingOnlineTranslationProvider.GEMINI))
            request(key(crop = SourceContentRect(0, 0, 100, 100)))
            assertEquals(7, calls)
        } finally { service.close(); workers.cancel() }
    }

    @Test fun twelvePageLruAndCharacterBudgetEvictWithoutKeepingBitmapsOrUnboundedText() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        var calls = 0
        try {
            suspend fun request(page: Int) = service.translate(key(page), { calls++; ocr() }, { listOf("Text") }, {})
            repeat(12) { request(it) }; val first = request(0); request(12)
            assertSame(first, request(0)); assertEquals(13, calls)
            request(1); assertEquals(14, calls)
            fun large() = ReadingPageOcrResult(100, 100, List(8) { ReadingOcrRegion("a".repeat(12000), ReadingTextBounds(0.0, 0.0, 1.0, 1.0)) })
            suspend fun largeRequest(page: Int) = service.translate(key(page), { calls++; large() }, { List(8) { "b".repeat(24000) } }, {})
            val largeFirst = largeRequest(100); largeRequest(101)
            assertNotSame(largeFirst, largeRequest(100))
        } finally { service.close(); workers.cancel() }
    }

    @Test fun invalidationCannotPublishOrRemoveANewerSameKeyRequestAndCancelsOldWaiters() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        val oldGate = CompletableDeferred<Unit>(); val newGate = CompletableDeferred<Unit>(); var calls = 0
        try {
            suspend fun request() = service.translate(key(), { ocr() }, {
                calls++; withContext(NonCancellable) { if (calls == 1) oldGate.await() else newGate.await() }; listOf("Result")
            }, {})
            val old = async(start = CoroutineStart.UNDISPATCHED) { request() }
            service.invalidate()
            val fresh = async(start = CoroutineStart.UNDISPATCHED) { request() }
            oldGate.complete(Unit); assertNull(old.await())
            val coalesced = async(start = CoroutineStart.UNDISPATCHED) { request() }
            assertEquals(2, calls); newGate.complete(Unit)
            assertSame(fresh.await(), coalesced.await())
        } finally { oldGate.complete(Unit); newGate.complete(Unit); service.close(); workers.cancel() }
    }

    @Test fun authorityIsCheckedForCacheHitsAndRetirementDuringVerificationReturnsNoResult() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        val gate = CompletableDeferred<Unit>(); var valid = true
        try {
            service.translate(key(), { ocr() }, { listOf("Text") }, {})
            try { service.translate(key(), { error("Stale cache fetched") }, { error("Stale cache translated") }, { throw IOException("retired") }); fail("Stale cache exposed") }
            catch (_: IOException) { }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                service.translate(key(), { error("Retired fetch") }, { error("Retired translation") }, { gate.await(); check(valid) })
            }
            service.invalidate(); valid = false; gate.complete(Unit); assertNull(waiting.await())
            service.close()
            try { service.translate(key(), { ocr() }, { listOf("Text") }, {}); fail("Closed reader accepted work") }
            catch (_: IllegalStateException) { }
        } finally { gate.complete(Unit); service.close(); workers.cancel() }
    }

    @Test fun pendingWorkIsBoundedAndAnExistingRequestStillCoalescesAtTheLimit() = runBlocking<Unit> {
        val workers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val service = ReadingPageTranslationService(workers)
        val gate = CompletableDeferred<Unit>(); var calls = 0
        try {
            suspend fun request(page: Int) = service.translate(key(page), { calls++; gate.await(); ocr() }, { listOf("Text") }, {})
            val waiting = (0 until 12).map { page -> async(start = CoroutineStart.UNDISPATCHED) { request(page) } }
            val coalesced = async(start = CoroutineStart.UNDISPATCHED) { request(0) }
            assertEquals(12, calls)
            try { request(12); fail("Unbounded pending native work") } catch (_: IllegalStateException) { }
            assertEquals(12, calls); gate.complete(Unit)
            val results = waiting.awaitAll(); assertSame(results.first(), coalesced.await())
        } finally { gate.complete(Unit); service.close(); workers.cancel() }
    }
}

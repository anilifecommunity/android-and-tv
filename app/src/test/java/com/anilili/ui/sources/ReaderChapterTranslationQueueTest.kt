package com.anilili.ui.sources

import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.*
import com.anilili.data.reading.*
import com.anilili.data.storage.AccountScope
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ReaderChapterTranslationQueueTest {
    @Test fun closingChapterWorkCannotCancelTheParentReaderScope() {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val queue = ReaderChapterTranslationQueue(parent, reader(1), { error("No explicit pass") }, {})
        try { queue.close(); assertTrue(parent.isActive) } finally { queue.close(); parent.cancel() }
    }
    @Test fun optionalMemoryFailurePausesWithoutCancellingTheReaderAndNeedsExplicitResume() = runBlocking<Unit> {
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(1)
        var calls = 0
        val queue = ReaderChapterTranslationQueue(parent, owner, {
            if (++calls == 1) throw OutOfMemoryError("fixture")
            translated(owner, it)
        }, {})
        try {
            queue.start(0)
            val paused = queue.finished()
            assertEquals(ReaderChapterTranslationIssue.MEMORY_LIMIT, paused.issue); assertEquals(0, paused.completed)
            assertTrue(parent.isActive); assertEquals(1, calls)
            assertTrue(queue.start(0)); assertEquals(1, queue.finished().completed); assertEquals(2, calls)
        } finally { queue.close(); parent.cancel() }
    }
    private val source = MediaSourceRef("js", "repository", "source", "show", IdentityProvenance("fixture"))
    private val media = MediaRef(MediaKind.MANGA, source.mediaKey(MediaKind.MANGA), emptyList(), sourceRef = source)
    private fun reader(count: Int = 4, chapter: String = "1") = SourceImageReaderState(SourceMediaUnit("profile", "a".repeat(64), media,
        chapter, "private-$chapter", "Chapter $chapter", chapter, null, null, null, null, null, null, null), false,
        pageIds = (0 until count).map { "image-sha256-" + it.toString(16).padStart(64, '0') }, account = AccountScope("profile", null))
    private fun translated(owner: SourceImageReaderState, page: Int, large: Boolean = false): ReaderPageTranslation {
        val selected = ReaderTranslationPage(owner, owner, page, null, "a".repeat(64))
        val key = ReadingPageTranslationKey(selected.pageId, "ja", "en", ReadingTranslationEngine.OFFLINE, ReadingOnlineTranslationProvider.GOOGLE, null)
        val regions = if (large) List(8) { ReadingTranslatedRegion("a".repeat(12500), "b".repeat(25000), ReadingTextBounds(.1, .1, .8, .8)) }
            else listOf(ReadingTranslatedRegion("original", "translated", ReadingTextBounds(.1, .1, .8, .8)))
        return ReaderPageTranslation(selected, key, ReadingPageTranslationResult(100, 100, regions))
    }
    private suspend fun ReaderChapterTranslationQueue.finished() = withTimeout(5000) { state.first { !it.running } }

    @Test fun visiblePageIsFirstAndASecondStartCannotDuplicateTheOwnedPass() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader()
        val gate = CompletableDeferred<Unit>(); val calls = mutableListOf<Int>(); var checks = 0
        val queue = ReaderChapterTranslationQueue(scope, owner, translate = { calls += it; gate.await(); translated(owner, it) }, verify = { checks++ })
        try {
            assertTrue(queue.start(2)); assertEquals(listOf(2), calls)
            assertFalse(queue.start(0)); assertFalse(queue.retryFailed()); assertFalse(queue.releaseResults())
            gate.complete(Unit)
            val state = queue.finished()
            assertEquals(listOf(2, 3, 0, 1), calls); assertEquals(4, state.completed); assertEquals(4, state.retained)
            assertEquals(0, state.failed); assertFalse(state.stopped); assertTrue(checks >= 8)
            assertEquals(0, queue.result(0)!!.page.page); assertFalse(queue.start(0))
        } finally { gate.complete(Unit); queue.close(); scope.cancel() }
    }

    @Test fun stoppingFinishesOnlyTheCurrentPageAndResumeSkipsPaidCompletedPages() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader()
        val gate = CompletableDeferred<Unit>(); val calls = mutableListOf<Int>()
        val queue = ReaderChapterTranslationQueue(scope, owner, { calls += it; gate.await(); translated(owner, it) }, {})
        try {
            queue.start(2); queue.requestStop(); assertTrue(queue.state.value.stopRequested)
            gate.complete(Unit)
            val stopped = queue.finished()
            assertTrue(stopped.stopped); assertEquals(1, stopped.completed); assertEquals(listOf(2), calls)
            assertTrue(queue.start(0)); assertEquals(4, queue.finished().completed)
            assertEquals(listOf(2, 0, 1, 3), calls)
        } finally { gate.complete(Unit); queue.close(); scope.cancel() }
    }

    @Test fun failedOnlyRetryKeepsSuccessfulResultsAndDoesNotStorePrivateExceptions() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(3)
        val calls = mutableListOf<Int>(); var fail = true
        val queue = ReaderChapterTranslationQueue(scope, owner, {
            calls += it; if (it == 1 && fail) throw IOException("private-key https://private.example/page")
            translated(owner, it)
        }, {})
        try {
            queue.start(0); val first = queue.finished()
            assertEquals(2, first.completed); assertEquals(1, first.failed); assertNull(queue.result(1))
            assertFalse(first.toString().contains("private-key")); assertFalse(first.toString().contains("https://"))
            val existing = queue.result(0); fail = false; assertTrue(queue.retryFailed())
            assertEquals(3, queue.finished().completed); assertEquals(0, queue.state.value.failed)
            assertEquals(listOf(0, 1, 2, 1), calls); assertSame(existing, queue.result(0))
        } finally { queue.close(); scope.cancel() }
    }

    @Test fun expiredAuthorityAndForeignResultsCannotBePublishedOrAdvanceCompletedCounts() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(2)
        var current = true; var calls = 0
        val retired = ReaderChapterTranslationQueue(scope, owner, { calls++; current = false; translated(owner, it) }, { check(current) })
        val foreign = reader(2, "foreign")
        val mismatch = ReaderChapterTranslationQueue(scope, owner, { translated(foreign, it) }, {})
        try {
            retired.start(0); val state = retired.finished()
            assertEquals(ReaderChapterTranslationIssue.READER_RETIRED, state.issue)
            assertEquals(1, calls); assertEquals(0, state.completed); assertNull(retired.result(0))
            mismatch.start(0); val rejected = mismatch.finished()
            assertEquals(0, rejected.completed); assertEquals(2, rejected.failed); assertNull(mismatch.result(0))
        } finally { retired.close(); mismatch.close(); scope.cancel() }
    }

    @Test fun closeRejectsLateUncooperativeCompletionAndADeadScopeCannotLeaveARunningQueue() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(2)
        val gate = CompletableDeferred<Unit>(); val returned = CompletableDeferred<Unit>()
        val queue = ReaderChapterTranslationQueue(scope, owner, {
            withContext(NonCancellable) { gate.await(); returned.complete(Unit) }; translated(owner, it)
        }, {})
        try {
            queue.start(0); queue.close(); gate.complete(Unit); withTimeout(5000) { returned.await() }
            assertFalse(queue.state.value.running); assertEquals(0, queue.state.value.completed); assertNull(queue.result(0)); assertFalse(queue.start(0))
            scope.cancel()
            val dead = ReaderChapterTranslationQueue(scope, owner, { error("Dead scope fetched a page") }, {})
            try { assertFalse(dead.start(0)); assertFalse(dead.state.value.running) } finally { dead.close() }
        } finally { gate.complete(Unit); queue.close(); scope.cancel() }
    }

    @Test fun memoryPauseKeepsTheCurrentPaidResultAndExplicitDiscardNeverResubmitsCompletedIds() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(3); val calls = mutableListOf<Int>()
        val queue = ReaderChapterTranslationQueue(scope, owner, { calls += it; translated(owner, it, large = true) }, {})
        try {
            queue.start(0); val paused = queue.finished()
            assertEquals(ReaderChapterTranslationIssue.MEMORY_LIMIT, paused.issue); assertEquals(2, paused.completed)
            assertEquals(2, paused.retained); assertNotNull(queue.result(1)); assertEquals(listOf(0, 1), calls)
            assertFalse(queue.start(2)); assertTrue(queue.releaseResults()); assertNull(queue.result(0))
            assertEquals(2, queue.state.value.completed); assertEquals(0, queue.state.value.retained)
            assertTrue(queue.start(0)); assertEquals(3, queue.finished().completed); assertEquals(listOf(0, 1, 2), calls)
        } finally { queue.close(); scope.cancel() }
    }

    @Test fun invalidProviderConfigurationStopsTheBatchUntilAnExplicitRetry() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined); val owner = reader(3)
        val calls = mutableListOf<Int>(); var configured = false
        val queue = ReaderChapterTranslationQueue(scope, owner, {
            calls += it; if (!configured) throw ReadingTranslationException("invalid_api_key")
            translated(owner, it)
        }, {})
        try {
            queue.start(0); val stopped = queue.finished()
            assertEquals(ReaderChapterTranslationIssue.PROVIDER_ATTENTION, stopped.issue); assertEquals(listOf(0), calls)
            assertEquals(1, stopped.failed); configured = true
            queue.retryFailed(); assertEquals(1, queue.finished().completed)
            queue.start(1); assertEquals(3, queue.finished().completed); assertEquals(listOf(0, 0, 1, 2), calls)
        } finally { queue.close(); scope.cancel() }
    }
}

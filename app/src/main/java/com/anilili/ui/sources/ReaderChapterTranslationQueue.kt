package com.anilili.ui.sources

import com.anilili.data.reading.ReadingTranslationException
import com.anilili.data.reading.ReadingPageTranslationService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ReaderChapterTranslationIssue { MEMORY_LIMIT, PROVIDER_ATTENTION, READER_RETIRED }
internal data class ReaderChapterTranslationState(val total: Int, val completed: Int = 0, val retained: Int = 0,
    val failed: Int = 0, val running: Boolean = false, val stopRequested: Boolean = false, val stopped: Boolean = false,
    val currentPage: Int? = null, val issue: ReaderChapterTranslationIssue? = null, val revision: Long = 0)

/** One reader-owned, visible-first chapter pass; no implicit retry or repeated paid call for discarded results. */
internal class ReaderChapterTranslationQueue(parentScope: CoroutineScope, val owner: SourceImageReaderState,
    private val translate: suspend (Int) -> ReaderPageTranslation, private val verify: suspend () -> Unit) : AutoCloseable {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    var translations = ReadingPageTranslationService(scope)
        private set
    private val lock = Any()
    private val total = owner.pageCount.also { require(it in 1..6000) }
    private val completed = mutableSetOf<Int>()
    private val failed = linkedSetOf<Int>()
    private val results = mutableMapOf<Int, ReaderPageTranslation>()
    private var characters = 0
    private var generation = 0L
    private var closed = false
    private var stop = false
    private var work: Job? = null
    private val mutableState = MutableStateFlow(ReaderChapterTranslationState(total))
    val state = mutableState.asStateFlow()

    fun result(page: Int): ReaderPageTranslation? = synchronized(lock) { results[page] }
    fun start(visiblePage: Int): Boolean {
        require(visiblePage in 0 until total)
        return start((visiblePage until total).toList() + (0 until visiblePage).toList())
    }
    fun retryFailed(): Boolean = start(synchronized(lock) { failed.toList() })

    private fun start(order: List<Int>): Boolean {
        val next = synchronized(lock) {
            if (closed || work != null || !scope.isActive) return false
            if (characters >= TEXT_BUDGET) {
                publish(mutableState.value.copy(issue = ReaderChapterTranslationIssue.MEMORY_LIMIT, stopped = true))
                return false
            }
            val pending = order.filter { it !in completed }
            if (pending.isEmpty()) return false
            val epoch = ++generation
            stop = false
            publish(mutableState.value.copy(running = true, stopRequested = false, stopped = false, issue = null))
            val created = scope.launch(start = CoroutineStart.LAZY) { process(epoch, pending) }
            work = created
            created.invokeOnCompletion {
                synchronized(lock) {
                    if (generation == epoch) {
                        work = null
                        publish(mutableState.value.copy(running = false, stopRequested = false, currentPage = null,
                            stopped = stop || mutableState.value.issue != null))
                    }
                }
            }
            created
        }
        next.start()
        return !next.isCancelled
    }

    private suspend fun process(epoch: Long, order: List<Int>) {
        try {
            for (page in order) {
                val proceed = synchronized(lock) {
                    if (closed || generation != epoch || stop) false
                    else if (characters >= TEXT_BUDGET) {
                        publish(mutableState.value.copy(issue = ReaderChapterTranslationIssue.MEMORY_LIMIT)); false
                    } else { publish(mutableState.value.copy(currentPage = page)); true }
                }
                if (!proceed) break
                verify(); currentCoroutineContext().ensureActive()
                try {
                    val result = translate(page)
                    verify(); currentCoroutineContext().ensureActive()
                    check(result.page.owner === owner && result.page.page == page && result.key.pageId == result.page.pageId)
                    synchronized(lock) {
                        if (closed || generation != epoch) return
                        results.put(page, result)?.let { characters -= it.result.characters }
                        characters += result.result.characters
                        completed += page; failed -= page
                        publish(mutableState.value)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: OutOfMemoryError) {
                    synchronized(lock) { if (!closed && generation == epoch) {
                        stop = true; publish(mutableState.value.copy(issue = ReaderChapterTranslationIssue.MEMORY_LIMIT))
                    } }
                }
                catch (error: Exception) {
                    verify(); currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        if (closed || generation != epoch) return
                        failed += page
                        if ((error as? ReadingTranslationException)?.code in STOP_PROVIDER_ERRORS) {
                            stop = true
                            publish(mutableState.value.copy(issue = ReaderChapterTranslationIssue.PROVIDER_ATTENTION))
                        } else publish(mutableState.value)
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            synchronized(lock) { if (!closed && generation == epoch) publish(mutableState.value.copy(issue = ReaderChapterTranslationIssue.READER_RETIRED)) }
        }
    }

    fun requestStop() = synchronized(lock) {
        if (work != null) { stop = true; publish(mutableState.value.copy(stopRequested = true)) }
    }

    /** Explicitly discard retained text before continuing; completed IDs prevent automatic rebilling. */
    fun releaseResults(): Boolean = synchronized(lock) {
        if (closed || work != null) false else {
            results.clear(); characters = 0
            translations.close(); translations = ReadingPageTranslationService(scope)
            publish(mutableState.value.copy(issue = null)); true
        }
    }

    override fun close() {
        val old = synchronized(lock) {
            closed = true; generation++; stop = true
            results.clear(); completed.clear(); failed.clear(); characters = 0
            val old = work; work = null
            publish(ReaderChapterTranslationState(total, stopped = true)); old
        }
        old?.cancel()
        translations.close(); scope.cancel()
    }

    private fun publish(value: ReaderChapterTranslationState) {
        mutableState.value = value.copy(completed = completed.size, retained = results.size, failed = failed.size, revision = mutableState.value.revision + 1)
    }

    private companion object {
        // Finish the current bounded page, then pause; hard text peak is below 800,000 characters.
        const val TEXT_BUDGET = 500_000
        val STOP_PROVIDER_ERRORS = setOf("missing_api_key", "invalid_api_key", "provider_rate_limited", "provider_unavailable",
            "missing_google_play_services", "unsupported_android_version", "offline_translation_unavailable", "ocr_model_missing", "translation_model_missing")
    }
}

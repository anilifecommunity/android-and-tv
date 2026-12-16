package com.anilili.data.reading

import java.util.LinkedHashMap
import kotlinx.coroutines.*

/** Reader-owned text cache and single-flight work; it never receives image paths or source headers. */
internal class ReadingPageTranslationService(private val scope: CoroutineScope) : AutoCloseable {
    private val lock = Any()
    private var generation = 0L
    private var closed = false
    private val cache = LinkedHashMap<ReadingPageTranslationKey, ReadingPageTranslationResult>(16, .75f, true)
    private val pending = mutableMapOf<ReadingPageTranslationKey, Deferred<ReadingPageTranslationResult?>>()
    private var characters = 0

    private fun current(epoch: Long) = synchronized(lock) { !closed && generation == epoch }

    suspend fun translate(key: ReadingPageTranslationKey, recognize: suspend () -> ReadingPageOcrResult,
        translate: suspend (List<String>) -> List<String>, verify: suspend () -> Unit): ReadingPageTranslationResult? {
        val epoch = synchronized(lock) { check(!closed) { "Reader translation is closed" }; generation }
        try { verify() } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!current(epoch)) return null else throw error
        }
        val canonical = key.canonical()
        var hit: ReadingPageTranslationResult? = null
        val request = synchronized(lock) {
            if (!current(epoch)) return@synchronized null
            hit = cache[canonical]
            if (hit != null) return@synchronized null
            pending[canonical] ?: run {
                check(pending.size < 12) { "Too many reading translation requests" }
                val created = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val ocr = recognize()
                        if (!current(epoch)) return@async null
                        val translations = if (ocr.regions.isEmpty()) emptyList() else translate(ocr.regions.map { it.text })
                        if (!current(epoch)) return@async null
                        if (translations.size != ocr.regions.size) throw ReadingTranslationException("translation_result_mismatch")
                        val result = ReadingPageTranslationResult(ocr.width, ocr.height, ocr.regions.mapIndexed { index, region ->
                            ReadingTranslatedRegion(region.text, translations[index], region.bounds)
                        })
                        verify()
                        synchronized(lock) {
                            if (!current(epoch)) null else {
                                cache.put(canonical, result)?.let { characters -= it.characters }
                                characters += result.characters
                                while (cache.size > 12 || characters > 500_000) {
                                    val first = cache.entries.iterator()
                                    characters -= first.next().value.characters; first.remove()
                                }
                                result
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { if (!current(epoch)) null else throw error }
                }
                pending[canonical] = created
                created.invokeOnCompletion { synchronized(lock) { if (pending[canonical] === created) pending.remove(canonical) } }
                created
            }
        }
        if (!current(epoch)) return null
        val result = hit ?: try { request?.await() }
        catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!current(epoch)) null else throw cancelled
        }
        if (!current(epoch)) return null
        try { verify() } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!current(epoch)) return null else throw error
        }
        return if (current(epoch)) result else null
    }

    fun invalidate() {
        val stale = synchronized(lock) { generation++; pending.values.toList().also { pending.clear() } }
        stale.forEach { it.cancel() }
    }

    override fun close() {
        synchronized(lock) { closed = true; cache.clear(); characters = 0 }
        invalidate()
    }
}

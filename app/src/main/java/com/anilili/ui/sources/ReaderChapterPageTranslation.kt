package com.anilili.ui.sources

import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.reading.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

/** Preloaded bytes move to the OCR child once; an abandoned cache hit closes its unused lease. */
internal class ReaderTranslationImageHandoff(private val image: SourceImageFile,
    private val reload: suspend () -> SourceImageFile) : AutoCloseable {
    private val state = AtomicInteger(0)
    suspend fun load(): SourceImageFile {
        currentCoroutineContext().ensureActive()
        if (state.compareAndSet(0, 1)) return image
        if (state.get() == 1) return reload()
        throw CancellationException("Reading translation image retired")
    }
    override fun close() { if (state.compareAndSet(0, 2)) image.close() }
}

internal suspend fun translateReaderChapterPage(root: SourceImageReaderState, owner: SourceImageReaderState, index: Int,
    configuration: ReadingPageTranslationKey, service: ReadingPageTranslationService, nativeConsent: Boolean,
    onlineConsent: Boolean): ReaderPageTranslation = withContext(Dispatchers.IO) {
    if (!nativeConsent) throw ReadingTranslationException("recognition_consent_required")
    if (configuration.engine == ReadingTranslationEngine.ONLINE && !onlineConsent) throw ReadingTranslationException("online_consent_required")
    verifyReaderTranslationPage(root, owner, index)
    val image = owner.loadPage(index)
    val page = try { ReaderTranslationPage(root, owner, index, null,
        image.contentSha256 ?: throw ReadingTranslationException("image_revision_changed")) }
        catch (error: Throwable) { image.close(); throw error }
    ReaderTranslationImageHandoff(image, page::load).use { input ->
        val key = configuration.copy(pageId = page.pageId, crop = null)
        val result = service.translate(key, recognize = {
            AppGraph.readingTranslation.recognize(key.source, load = input::load, verify = page::verify)
        }, translate = { texts ->
            if (key.engine == ReadingTranslationEngine.OFFLINE) AppGraph.readingTranslation.translate(texts, key.source, key.target, page::verify)
            else AppGraph.readingOnlineTranslation.translate(key.provider, texts, key.source, key.target, onlineConsent, page::verify)
        }, verify = page::verify) ?: throw CancellationException("Chapter translation retired")
        ReaderPageTranslation(page, key, result)
    }
}

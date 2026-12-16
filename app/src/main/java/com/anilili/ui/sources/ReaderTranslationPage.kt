package com.anilili.ui.sources

import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceImageFile
import com.anilili.data.extensions.extensionSha256
import com.anilili.data.reading.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The actual chapter/page owning the visible pixels, including adjacent strip chapters. */
internal class ReaderTranslationPage(val root: SourceImageReaderState, val owner: SourceImageReaderState,
    val page: Int, val crop: SourceContentRect?, val revision: String, val displayScale: Double = 1.0) {
    init { require(page in 0 until owner.pageCount && revision.matches(Regex("[0-9a-f]{64}")) && displayScale.isFinite() && displayScale > 0) }
    val pageId = "image-sha256-" + extensionSha256((sourceStripPageIds(owner.unit, listOf(owner.pageIds[page])).single() + ":" + revision).toByteArray(Charsets.UTF_8))

    suspend fun load(): SourceImageFile {
        verify()
        val image = readingTranslationImage(owner.loadPage(page), revision)
        try {
            verify()
            return image
        } catch (error: Throwable) { image.close(); throw error }
    }

    suspend fun verify() {
        verifyReaderTranslationPage(root, owner, page)
    }
}

internal suspend fun verifyReaderTranslationPage(root: SourceImageReaderState, owner: SourceImageReaderState, page: Int) {
    require(page in 0 until owner.pageCount)
    currentCoroutineContext().ensureActive()
    check(if (root.strip == null) root === owner else root.strip!!.contains(owner)) { "Reading page retired" }
    AppGraph.requireReadingAccount(requireNotNull(owner.account))
    owner.verifyPage(page)
    AppGraph.requireReadingAccount(requireNotNull(owner.account))
    check(if (root.strip == null) root === owner else root.strip!!.contains(owner)) { "Reading page retired" }
    currentCoroutineContext().ensureActive()
}

internal class ReaderPageTranslation(val page: ReaderTranslationPage, val key: ReadingPageTranslationKey,
    val result: ReadingPageTranslationResult) {
    val google: Boolean get() = key.engine == ReadingTranslationEngine.OFFLINE || key.provider == ReadingOnlineTranslationProvider.GOOGLE
}

internal data class ReaderTranslationPresentation(val translation: ReaderPageTranslation, val overlay: ReadingTranslationOverlay)

internal fun readerVisibleTranslations(visible: List<ReaderTranslationPage>, queue: ReaderChapterTranslationQueue?,
    manual: ReaderPageTranslation?): List<ReaderPageTranslation> = visible.take(2).mapNotNull { page ->
    // shortcut: retain at most two visible page layouts; widen only after low-memory reader measurements.
    val result = manual?.takeIf { it.page.owner === page.owner && it.page.pageId == page.pageId }
        ?: queue?.takeIf { it.owner === page.owner }?.result(page.page)
    result?.takeIf { it.page.pageId == page.pageId }?.let { ReaderPageTranslation(page, it.key, it.result) }
}

/** A changed reload must release its staging/cache lease before a caller can retry. */
internal fun readingTranslationImage(image: SourceImageFile, expectedRevision: String): SourceImageFile {
    if (image.contentSha256 != expectedRevision) {
        image.close()
        throw ReadingTranslationException("image_revision_changed")
    }
    return image
}

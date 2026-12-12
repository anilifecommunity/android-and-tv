package com.anilili.ui.sources

import com.anilili.data.AppGraph
import com.anilili.data.reading.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The actual chapter/page owning the visible pixels, including adjacent strip chapters. */
internal class ReaderTranslationPage(val root: SourceImageReaderState, val owner: SourceImageReaderState,
    val page: Int, val crop: SourceContentRect?) {
    init { require(page in 0 until owner.pageCount) }
    val pageId = sourceStripPageIds(owner.unit, listOf(owner.pageIds[page])).single()

    suspend fun verify() {
        currentCoroutineContext().ensureActive()
        check(if (root.strip == null) root === owner else root.strip!!.contains(owner)) { "Reading page retired" }
        AppGraph.requireReadingAccount(requireNotNull(owner.account))
        owner.verifyPage(page)
        AppGraph.requireReadingAccount(requireNotNull(owner.account))
        check(if (root.strip == null) root === owner else root.strip!!.contains(owner)) { "Reading page retired" }
        currentCoroutineContext().ensureActive()
    }
}

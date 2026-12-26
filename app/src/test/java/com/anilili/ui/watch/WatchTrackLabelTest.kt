package com.anilili.ui.watch

import com.anilili.data.model.Category
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchTrackLabelTest {
    @Test fun originalFilmsNeverPromiseSubtitlesEvenWithLanguageFilters() {
        val option = WatchSourceOption("commons", Category.SUB, true, 1)
        assertEquals("Original (no captions)", option.trackLabel())
        assertEquals("Original (no captions)", option.trackLabel("Subtitled", listOf("Original (no captions)")))
    }

    @Test fun otherProvidersKeepTheirVariantAndLanguageLabels() {
        val option = WatchSourceOption("bee", Category.SUB, true, 1)
        assertEquals("SUB", option.trackLabel())
        assertEquals("Subtitled · English, Spanish", option.trackLabel("Subtitled", listOf("English", "Spanish")))
    }
}

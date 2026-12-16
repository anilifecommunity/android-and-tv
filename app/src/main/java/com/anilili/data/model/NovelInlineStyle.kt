package com.anilili.data.model

import kotlinx.serialization.Serializable

@Serializable
internal data class NovelInlineStyle(val start: Int, val end: Int, val bold: Boolean = false, val italic: Boolean = false) {
    init { require(start >= 0 && end > start && end <= 4 * 1024 * 1024 && (bold || italic)) }
}

internal fun validateNovelStyles(text: String, styles: List<NovelInlineStyle>) {
    require(styles.size <= 20_000)
    var previous = 0
    for (style in styles) {
        require(style.start >= previous && style.end <= text.length)
        require(style.start == 0 || !text[style.start].isLowSurrogate())
        require(style.end == text.length || !text[style.end].isLowSurrogate())
        previous = style.end
    }
}

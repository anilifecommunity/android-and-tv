package com.anilili.data.reading

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.anilili.data.model.NovelInlineStyle

/** Apply inline/spacing styles without inserting characters, so saved UTF16 anchors keep their meaning. */
internal fun novelWordSpacing(text: String, letter: Double, word: Double, styles: List<NovelInlineStyle> = emptyList(), base: Int = 0): AnnotatedString {
    require(letter.isFinite() && word.isFinite())
    if (word == 0.0 && styles.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        var index = 0
        while (index < text.length) {
            if (word == 0.0) break
            if (text[index] != ' ' && text[index] != '\u00a0') { index++; continue }
            val start = index++
            while (index < text.length && (text[index] == ' ' || text[index] == '\u00a0')) index++
            addStyle(SpanStyle(letterSpacing = (letter + word).sp), start, index)
        }
        var first = styles.binarySearch { it.end.compareTo(base + 1) }.let { if (it < 0) -it - 1 else it }
        while (first < styles.size && styles[first].start < base + text.length) {
            val range = styles[first++]
            addStyle(SpanStyle(fontWeight = if (range.bold) FontWeight.Bold else null, fontStyle = if (range.italic) FontStyle.Italic else null),
                maxOf(range.start, base) - base, minOf(range.end, base + text.length) - base)
        }
    }
}

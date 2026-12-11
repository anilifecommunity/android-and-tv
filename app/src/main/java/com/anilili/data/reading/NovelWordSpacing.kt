package com.anilili.data.reading

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.sp

/** Style spaces without inserting characters, so saved UTF16 anchors keep their meaning. */
internal fun novelWordSpacing(text: String, letter: Double, word: Double): AnnotatedString {
    require(letter.isFinite() && word.isFinite())
    if (word == 0.0) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        var index = 0
        while (index < text.length) {
            if (text[index] != ' ' && text[index] != '\u00a0') { index++; continue }
            val start = index++
            while (index < text.length && (text[index] == ' ' || text[index] == '\u00a0')) index++
            addStyle(SpanStyle(letterSpacing = (letter + word).sp), start, index)
        }
    }
}

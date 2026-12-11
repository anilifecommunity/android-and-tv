package com.anilili.ui.sources

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.sp
import com.anilili.R
import com.anilili.data.reading.ReaderPreferences

internal fun novelLayoutKey(preferences: ReaderPreferences) = listOf("fontSize", "lineHeight", "marginWidth", "fontFamily",
    "textAlignJustify", "paragraphSpacing", "letterSpacing", "wordSpacing", "novelTextDirection", "novelPaginated").map(preferences::value)

@Composable
internal fun novelReaderBackground(preferences: ReaderPreferences): Color {
    val tone = when (preferences.text("theme")) {
        "black" -> Color.Black
        "sepia" -> Color(0xFF2A2118)
        else -> MaterialTheme.colorScheme.background
    }
    return lerp(Color.Black, tone, preferences.number("novelBgOpacity").toFloat())
}

@Composable
internal fun novelReaderStyle(preferences: ReaderPreferences, background: Color): TextStyle {
    val family = when (preferences.text("fontFamily")) {
        "serif" -> FontFamily.Serif
        "system" -> FontFamily.Default
        else -> remember { FontFamily(Font(R.font.inter_regular)) }
    }
    val font = preferences.number("fontSize")
    return MaterialTheme.typography.bodyLarge.copy(
        color = if (background.luminance() < 0.35f) Color(0xFFE8EAED) else Color(0xFF121212),
        fontFamily = family, fontSize = font.sp, lineHeight = (font * preferences.number("lineHeight")).sp,
        letterSpacing = preferences.number("letterSpacing").sp,
        textAlign = if (preferences.flag("textAlignJustify")) TextAlign.Justify else TextAlign.Start,
        textDirection = when (preferences.text("novelTextDirection")) { "rtl" -> TextDirection.Rtl; "ltr" -> TextDirection.Ltr; else -> TextDirection.ContentOrLtr })
}

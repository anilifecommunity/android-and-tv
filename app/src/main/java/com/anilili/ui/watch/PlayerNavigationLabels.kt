package com.anilili.ui.watch

import androidx.compose.runtime.compositionLocalOf

/** Optional source-specific wording shared by the touch controls, remote and countdown card. */
internal data class PlayerNavigationLabels(
    val picker: String,
    val upNext: String?,
    val movie: Boolean = false,
    val season: Long? = null,
    val privateSession: Boolean = false,
)

internal val LocalPlayerLibrary = compositionLocalOf<(() -> Unit)?> { null }
internal val LocalPlayerNavigationLabels = compositionLocalOf<PlayerNavigationLabels?> { null }

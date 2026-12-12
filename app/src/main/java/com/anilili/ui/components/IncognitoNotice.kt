package com.anilili.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.privacy.IncognitoMode
import com.anilili.ui.dialogs.MidnightInlineNotice

@Composable
internal fun IncognitoIndicator(modifier: Modifier = Modifier) {
    val active by IncognitoMode.active.collectAsState()
    if (active) Surface(modifier, shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surface) {
        Text("Incognito", Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun IncognitoNotice() {
    val active by IncognitoMode.active.collectAsState()
    if (active) MidnightInlineNotice("Incognito: automatic history, progress and tracker updates are paused.")
}

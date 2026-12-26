package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.model.MediaKind
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.focusHighlight
import com.anilili.ui.dialogs.MidnightPage
import com.anilili.ui.dialogs.MidnightQuietAction
import com.anilili.ui.dialogs.MidnightSettingRow

/** The catalogue supplies episode order. A movie's editions stay together regardless of season metadata. */
internal fun moviePlayerGroups(units: List<SourceMediaUnit>, current: SourceMediaUnit): Map<Long?, List<SourceMediaUnit>> =
    units.filter {
        it.media.target == current.media.target && it.profileId == current.profileId &&
            it.configurationSha256 == current.configurationSha256
    }.groupBy { if (current.media.kind == MediaKind.TV) it.season else null }

@Composable
internal fun MoviePlayerPicker(
    units: List<SourceMediaUnit>,
    current: SourceMediaUnit,
    onSelect: (SourceMediaUnit) -> Unit,
    onClose: () -> Unit,
) {
    val movie = current.media.kind == MediaKind.MOVIE
    val groups = remember(units, current) { moviePlayerGroups(units, current) }
    val seasons = remember(groups) { groups.keys.toList() }
    var season by remember(current, groups) { mutableStateOf(if (movie) null else current.season) }
    val rows = groups[season].orEmpty()
    val tv = LocalAppDeviceProfile.current.isTv
    var focusCurrent by remember(current) { mutableStateOf(tv) }
    val focus = remember { FocusRequester() }
    MidnightPage(onDismiss = onClose) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(if (movie) "Editions" else "Episodes", style = MaterialTheme.typography.headlineSmall)
            MidnightQuietAction("Close", onClose)
        }
        if (seasons.size > 1) {
            val strip = rememberLazyListState(initialFirstVisibleItemIndex = seasons.indexOf(season).coerceAtLeast(0))
            LazyRow(state = strip, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(seasons, key = { it?.toString() ?: "unassigned" }) { option ->
                    FilterChip(
                        selected = option == season,
                        onClick = { season = option },
                        label = { Text(moviePlayerSeason(option)) },
                        modifier = Modifier.focusHighlight(),
                    )
                }
            }
        }
        key(season) {
            val start = remember(rows, current) { rows.indexOf(current).coerceAtLeast(0) }
            val scroll = rememberLazyListState(initialFirstVisibleItemIndex = start)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(vertical = 8.dp)) {
                items(rows, key = { it.unitId }) { unit ->
                    val selected = unit === current
                    val title = moviePlayerTitle(unit)
                    MidnightSettingRow(
                        title = title,
                        modifier = if (selected) Modifier.focusRequester(focus) else Modifier,
                        value = if (selected) "Playing" else null,
                        description = listOfNotNull(
                            unit.scanlatorLabel?.takeUnless { it == title },
                            unit.date,
                            unit.unavailable,
                        ).joinToString(" · ").ifEmpty { null },
                        enabled = unit.unavailable == null,
                        onClick = { if (selected) onClose() else onSelect(unit) },
                    )
                    if (selected && focusCurrent) LaunchedEffect(current) {
                        focus.requestFocus()
                        focusCurrent = false
                    }
                }
            }
        }
    }
}

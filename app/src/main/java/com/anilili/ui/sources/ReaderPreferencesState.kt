package com.anilili.ui.sources

import androidx.compose.runtime.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.reading.ReaderPreferenceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/** Only the active reader observes these profile-local settings. */
@Composable
internal fun readerPreferencesState(unit: SourceMediaUnit, attempt: Int): Pair<ReaderPreferenceState?, Boolean> {
    var state by remember(unit, attempt) { mutableStateOf<ReaderPreferenceState?>(null) }
    var failed by remember(unit, attempt) { mutableStateOf(false) }
    LaunchedEffect(unit, attempt) {
        AppGraph.mediaDatabase.changes.collect {
            try { state = AppGraph.readerPreferences.load(unit.profileId, unit.media); failed = false }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
        }
    }
    return state to failed
}

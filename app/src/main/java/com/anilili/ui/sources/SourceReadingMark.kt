package com.anilili.ui.sources

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.SourceMediaUnit
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.AccountScope
import com.anilili.ui.dialogs.MidnightQuietAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only composed visible chapter rows query progress; scrolling never loads every saved chapter. */
@Composable
internal fun SourceReadingMark(unit: SourceMediaUnit, enabled: Boolean, expectedAccount: AccountScope? = null) {
    val changes by AppGraph.mediaDatabase.changes.collectAsState()
    val progress = AppGraph.readingProgress
    var read by remember(unit) { mutableStateOf<Boolean?>(null) }
    var saving by remember(unit) { mutableStateOf(false) }
    var failed by remember(unit) { mutableStateOf(false) }
    var account by remember(unit) { mutableStateOf<AccountScope?>(null) }
    val scope = rememberCoroutineScope()
    fun currentProfile() = (Profiles.activeId.value ?: "default") == unit.profileId
    LaunchedEffect(unit, changes) {
        try {
            if (currentProfile()) {
                val captured = AppGraph.mediaDatabase.accountScope(unit.profileId)
                check(expectedAccount == null || captured == expectedAccount)
                read = progress.isRead(unit.profileId, unit.media, unit.unitId, captured)
                account = captured; failed = false
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    MidnightQuietAction(if (read == true) "Mark unread" else "Mark read", enabled = enabled && !saving && read != null,
        onClick = {
            val captured = account
            if (currentProfile() && captured != null) {
                val nextRead = read != true
                saving = true; failed = false
                scope.launch {
                    try {
                        check(expectedAccount == null || captured == expectedAccount)
                        progress.setRead(unit.profileId, unit.media, unit.unitId, nextRead, captured)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { saving = false }
                }
            }
        })
    if (failed) Text("Reading progress could not be saved or loaded. Reopen this chapter list to retry.")
}

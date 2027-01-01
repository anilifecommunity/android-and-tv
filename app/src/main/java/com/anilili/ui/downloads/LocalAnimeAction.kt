package com.anilili.ui.downloads

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.anilili.BuildConfig
import com.anilili.playback.DownloadLocations
import com.anilili.playback.FolderReview
import com.anilili.playback.TvVideoFolders
import com.anilili.playback.LocalAnimeLibrary
import com.anilili.playback.LocalAnimeMatcher
import com.anilili.ui.dialogs.MidnightDialogHost
import com.anilili.ui.dialogs.MidnightFilledAction
import com.anilili.ui.dialogs.MidnightModalTitle
import com.anilili.ui.dialogs.MidnightQuietAction
import com.anilili.ui.dialogs.MidnightRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LocalAnimeAction(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by LocalAnimeLibrary.state.collectAsState()
    var visible by rememberSaveable { mutableStateOf(false) }
    var pickerError by remember { mutableStateOf(false) }
    val noPicker = remember(context) { !DownloadLocations.canPickFolder(context) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var disconnect by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        visible = true
        if (uri != null) LocalAnimeLibrary.scan(uri)
        else if (BuildConfig.FLAVOR == "tv") pickerError = true
    }
    LaunchedEffect(Unit) {
        LocalAnimeLibrary.initialize(context)
        LocalAnimeLibrary.onOpen()
    }
    val action = when {
        state.busy -> "Scanning…"
        state.reviews.isNotEmpty() -> "Review (${state.reviews.size})"
        else -> "Auto-detect"
    }
    MidnightQuietAction(action, { visible = true }, modifier = modifier)
    if (!visible) return

    if (browsing) {
        TvFolderPicker { browsing = false }
        return
    }
    val close = { visible = false; disconnect = false }
    MidnightDialogHost(
        onDismiss = close,
        header = {
            MidnightModalTitle("Downloads", "Auto-detect anime", if (state.selected)
                "${state.label} · ${state.count} linked " + if (state.count == 1) "video" else "videos" else null)
        },
        footer = { MidnightQuietAction("Close", close, Modifier.fillMaxWidth()) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Select a folder of shows or episodes. Anilife sends title searches and anime IDs to AniList. Videos stay in place and appear in Downloads for everyone on this device.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (state.selected) Text(
                "Opening Downloads checks for new episodes. Choosing a different folder replaces the current links.",
                style = MaterialTheme.typography.bodySmall,
            )
            state.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            if (state.busy) {
                MidnightQuietAction("Cancel scan", LocalAnimeLibrary::cancel, Modifier.fillMaxWidth())
            } else if (disconnect) {
                Text("Remove all links to this folder? Original videos and watch progress will be kept.")
                MidnightFilledAction("Disconnect folder", {
                    disconnect = false
                    LocalAnimeLibrary.disconnect()
                }, Modifier.fillMaxWidth(), destructive = true)
                MidnightQuietAction("Keep folder", { disconnect = false }, Modifier.fillMaxWidth())
            } else {
                if (state.selected) {
                    MidnightFilledAction("Scan again", { LocalAnimeLibrary.scan() }, Modifier.fillMaxWidth())
                }
                if (!noPicker) MidnightQuietAction(if (state.selected) "Change folder" else "Choose folder", {
                    pickerError = false
                    try {
                        picker.launch(null)
                    } catch (_: android.content.ActivityNotFoundException) {
                        pickerError = true
                    } catch (_: SecurityException) {
                        pickerError = true
                    }
                }, Modifier.fillMaxWidth())
                if (pickerError || noPicker) {
                    if (BuildConfig.FLAVOR == "tv") {
                        Text("If the system picker is unavailable, allow video access to browse indexed folders. Only the folder you select will be matched.")
                        MidnightFilledAction("Browse TV folders", { browsing = true }, Modifier.fillMaxWidth())
                    } else Text("Install or enable a file manager with Android folder selection, then try again.")
                }
                if (state.reviews.isNotEmpty()) {
                    MidnightRule()
                    var cursor by remember { mutableIntStateOf(0) }
                    val i = cursor.coerceIn(state.reviews.indices)
                    val review = state.reviews[i]
                    Text("Review ${i + 1} of ${state.reviews.size}", style = MaterialTheme.typography.titleSmall)
                    key(review) { ReviewMatch(review) }
                    if (state.reviews.size > 1) {
                        MidnightQuietAction("Next title", { cursor = (i + 1) % state.reviews.size }, Modifier.fillMaxWidth())
                    }
                }
                if (state.hidden) MidnightQuietAction("Restore skipped and removed videos", {
                    LocalAnimeLibrary.scan(restoreHidden = true)
                }, Modifier.fillMaxWidth())
                if (state.selected) MidnightQuietAction("Disconnect folder", {
                    disconnect = true
                }, Modifier.fillMaxWidth(), destructive = true)
            }
        }
    }
}

@Composable
private fun TvFolderPicker(back: () -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(TvVideoFolders.allowed(context)) }
    var folders by remember { mutableStateOf<List<TvVideoFolders.Folder>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(granted) {
        if (!granted) permission.launch(TvVideoFolders.permission)
        else try {
            folders = TvVideoFolders.choices(context)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    MidnightDialogHost(
        onDismiss = back,
        header = { MidnightModalTitle("Downloads", "TV video folders", "Choose one folder including its subfolders.") },
        footer = { MidnightQuietAction("Back", back, Modifier.fillMaxWidth()) },
    ) {
        val choices = folders
        when {
            !granted -> Text("Allow video access in Android app settings to browse TV folders.")
            failed -> Text("Could not read the video library. Check storage access and try again.")
            choices == null -> Text("Finding folders…")
            choices.isEmpty() -> Text("No indexed videos found. Check that your drive is connected.")
            else -> {
                choices.drop(page * 12).take(12).forEach { folder ->
                    MidnightQuietAction(folder.label, {
                        LocalAnimeLibrary.scan(folder.uri)
                        back()
                    }, Modifier.fillMaxWidth())
                }
                if (page > 0) MidnightQuietAction("Previous folders", { page-- }, Modifier.fillMaxWidth())
                if ((page + 1) * 12 < choices.size) MidnightQuietAction("More folders", { page++ }, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ReviewMatch(review: FolderReview) {
    val scope = rememberCoroutineScope()
    val folder = review.folder
    var query by remember { mutableStateOf(LocalAnimeMatcher.query(folder.name)) }
    var choices by remember { mutableStateOf(review.matches) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    Text(folder.name, style = MaterialTheme.typography.titleMedium)
    Text("${folder.videos.size} videos · ${folder.videos.first().name}", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(query, { query = it.take(150) }, label = { Text("AniList title") },
        singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth())
    MidnightQuietAction(if (busy) "Searching…" else "Search AniList", {
        busy = true
        error = false
        scope.launch {
            try {
                choices = LocalAnimeLibrary.search(query)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }, Modifier.fillMaxWidth(), enabled = !busy && query.isNotBlank())
    if (error) Text("AniList could not be reached. Try again later.")
    else if (!busy && choices.isEmpty()) Text("No confident match. Try a different title.")
    for (anime in choices) {
        val details = listOfNotNull(anime.year?.toString(), if (anime.movie) "Movie" else anime.episodes?.let { "$it episodes" })
        MidnightFilledAction((listOf(anime.title) + details).joinToString(" · "), {
            LocalAnimeLibrary.review(review, anime)
        }, Modifier.fillMaxWidth(), enabled = !busy)
    }
    MidnightQuietAction("Skip this title", { LocalAnimeLibrary.review(review, null) }, Modifier.fillMaxWidth())
}

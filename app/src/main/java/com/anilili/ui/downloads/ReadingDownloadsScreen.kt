package com.anilili.ui.downloads

import android.text.format.Formatter
import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.anilili.data.AppGraph
import com.anilili.data.model.*
import com.anilili.data.profiles.Profiles
import com.anilili.data.storage.AccountScope
import com.anilili.playback.DeviceDownloadAccess
import com.anilili.playback.DownloadLocation
import com.anilili.playback.DownloadLocationFiles
import com.anilili.playback.DownloadLocations
import com.anilili.ui.components.PageTitleBar
import com.anilili.ui.dialogs.*
import com.anilili.ui.sources.SourceImageReader
import com.anilili.ui.sources.SourceNovelReader
import com.anilili.ui.theme.appCanvas
import kotlinx.coroutines.*

@Composable
internal fun ReadingDownloadsScreen(onVideo: () -> Unit, modifier: Modifier = Modifier,
    initialDownload: ReadingDownload? = null, initialAccount: AccountScope? = null) {
    val vm: ReadingDownloadsViewModel = viewModel(key = "reading-downloads")
    val state by vm.state.collectAsState()
    val profile by Profiles.activeId.collectAsState()
    val current = state.account?.profileId == (profile ?: "default") && (initialAccount == null || initialAccount == state.account)
    var initialOpened by remember(vm, initialDownload, initialAccount) { mutableStateOf(false) }
    LaunchedEffect(vm, state.account, state.loading, state.busy, initialDownload, initialAccount) {
        if (!initialOpened && initialDownload != null && initialAccount != null && state.account == initialAccount && !state.loading && !state.busy) {
            initialOpened = true
            vm.open(initialDownload)
        }
    }
    val queue = remember { AppGraph.readingDownloadQueue }
    val live by queue.active.collectAsState()
    val queueMessage by queue.message.collectAsState()
    val lifecycle = LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    DisposableEffect(vm, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> when (event) {
            Lifecycle.Event.ON_START -> vm.show()
            Lifecycle.Event.ON_STOP -> vm.stop()
            else -> Unit
        } }
        lifecycle?.addObserver(observer)
        if (lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true) vm.show()
        onDispose { lifecycle?.removeObserver(observer); vm.stop() }
    }
    if (initialAccount != null && !current) {
        MidnightPage(onDismiss = onVideo) {
            Text("Reading downloads", style = MaterialTheme.typography.headlineSmall)
            if (state.loading || state.account == null) CircularProgressIndicator()
            else Text("The selected profile or account changed. Return to your library and open the saved chapter again.")
        }
        return
    }
    state.reader?.takeIf { current }?.let { reader ->
        SourceImageReader(reader, reader.chapters, state.busy, state.message, vm::position, vm::flush, vm::chapter, vm::back,
            vm::retrySave, if (state.saveFailed) vm::leaveUnsaved else null)
        return
    }
    state.novel?.takeIf { current }?.let { reader ->
        SourceNovelReader(reader, reader.chapters, state.busy, state.message, vm::novelPosition, vm::chapter, vm::back,
            vm::retrySave, if (state.saveFailed) vm::leaveUnsaved else null)
        return
    }
    BackHandler(onBack = onVideo)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var acting by remember { mutableStateOf(false) }
    var actionMessage by remember(state.account) { mutableStateOf<String?>(null) }
    var remove by remember(state.account) { mutableStateOf<ReadingDownload?>(null) }
    var pendingExport by remember(state.account) { mutableStateOf<Triple<AccountScope, Set<String>, Boolean>?>(null) }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingExport; pendingExport = null
        if (granted && pending != null && pending.first == state.account && pending.first.profileId == (Profiles.activeId.value ?: "default")) vm.export(pending.second, pending.third)
        else if (!granted) actionMessage = "Storage permission is needed for the selected save location. Grant it or choose another location in Download settings."
    }
    if (current && state.exportChapters.isNotEmpty()) ReadingEpubDialog(state.exportChapters, actionMessage, { ids, numbers ->
        val account = state.account
        if (account != null) {
            if (DownloadLocations.current(context) is DownloadLocation.PrimaryDownloads && DeviceDownloadAccess.needsWritePermission(context)) {
                pendingExport = Triple(account, ids, numbers); storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else vm.export(ids, numbers)
        }
    }, vm::dismissExport)
    val scroll = key(state.account) { rememberLazyListState() }
    fun action(block: suspend (AccountScope) -> Unit) {
        val account = state.account ?: return
        if (acting || !current) return
        acting = true; actionMessage = null
        scope.launch {
            try { block(account) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { actionMessage = "The download action could not be completed. Check your profile and available storage, then retry." }
            finally { acting = false }
        }
    }
    remove?.takeIf { current }?.let { record -> MidnightConfirmDialog(
        kicker = "Reading downloads", title = "Remove this saved chapter?",
        body = "${record.seriesTitle} · ${record.title} will be removed from this device. Your reading progress stays saved.",
        confirmText = "Remove chapter",
        onConfirm = { remove = null; action { queue.cancel(it, record.id, deleteCompleted = true) } }, onDismiss = { remove = null }) }
    Column(modifier.fillMaxSize().appCanvas()) {
        PageTitleBar(title = "Reading downloads", subtitle = if (current) "${state.total} chapters on this profile" else "Loading profile")
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MidnightQuietAction("Video downloads", onVideo, enabled = !state.busy)
            MidnightQuietAction("Cancel queued downloads", { action { queue.cancelAll(it) } }, enabled = current && !acting && !state.loading && !state.busy)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            state.exportProgress?.takeIf { current }?.let { progress -> item {
                Text(progress); LinearProgressIndicator(Modifier.fillMaxWidth())
                MidnightQuietAction("Cancel export", vm::cancelExport)
            } }
            state.exported?.takeIf { current }?.let { file -> item { MidnightInlineNotice("${DownloadLocationFiles.describeSaved(context, file.uri)} · ${file.fileName}") } }
            if (!state.loading && current && state.rows.isEmpty()) item { Text("No reading downloads here yet. Save chapters from a source's chapter list.") }
            items(if (current) state.rows else emptyList(), key = { it.id }) { stored ->
                val row = live?.takeIf { it.account == state.account && it.record.id == stored.id && it.record.folderId == stored.folderId }?.record ?: stored
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.seriesTitle, style = MaterialTheme.typography.titleMedium)
                    Text(row.title, style = MaterialTheme.typography.bodyLarge)
                    val status = when (row.status) {
                        ReadingDownloadStatus.QUEUED -> "Queued"
                        ReadingDownloadStatus.DOWNLOADING -> if (row.ref.kind == MediaKind.NOVEL) "Saving chapter" else "Saving ${row.pagesDone} / ${row.pageCount} pages"
                        ReadingDownloadStatus.DONE -> if (row.id in state.unavailable) "Saved files unavailable" else if (row.ref.kind == MediaKind.NOVEL) "Saved chapter" else "Saved · ${row.pageCount} pages"
                        ReadingDownloadStatus.FAILED -> when (row.failure) {
                            ReadingDownloadFailure.STORAGE -> "Not enough storage"
                            ReadingDownloadFailure.BINDING_CHANGED -> "Source information needs to be refreshed"
                            null -> "Interrupted"
                            else -> "Download failed"
                        }
                    }
                    Text("$status · ${Formatter.formatShortFileSize(context, row.bytes)}", style = MaterialTheme.typography.bodyMedium)
                    if (row.status == ReadingDownloadStatus.DOWNLOADING) {
                        if (row.ref.kind == MediaKind.NOVEL) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress = { row.progress.toFloat() }, modifier = Modifier.fillMaxWidth())
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (row.status == ReadingDownloadStatus.DONE) {
                            MidnightQuietAction("Read offline", { vm.open(row) }, enabled = !acting && !state.busy && row.id !in state.unavailable)
                            if (row.ref.kind == MediaKind.NOVEL) MidnightQuietAction("Export EPUB", { actionMessage = null; vm.prepareExport(row) }, enabled = !acting && !state.busy && row.id !in state.unavailable)
                            MidnightQuietAction("Remove", { remove = row }, enabled = !acting && !state.busy, destructive = true)
                        } else {
                            if (row.status == ReadingDownloadStatus.FAILED) MidnightQuietAction("Retry", { action { queue.retry(it, row.id) } }, enabled = !acting)
                            MidnightQuietAction("Cancel", { action { queue.cancel(it, row.id) } }, enabled = !acting)
                        }
                    }
                }
            }
            if (current && state.total > 100) item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MidnightQuietAction("Previous", { vm.page(-1) }, enabled = state.offset > 0 && !acting)
                Text("${state.offset + 1}–${minOf(state.offset + 100L, state.total)} of ${state.total}")
                MidnightQuietAction("Next", { vm.page(1) }, enabled = state.offset + 100 < state.total && !acting)
            } }
            listOfNotNull(state.message, queueMessage, actionMessage).distinct().forEach { message -> item { MidnightInlineNotice(message) } }
        }
    }
}

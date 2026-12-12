package com.anilili.ui.sources

import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anilili.playback.SleepTimer
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.dialogs.*
import com.anilili.ui.watch.*

@Composable
internal fun SourceVideoScreen(video: SourceVideoState, busy: Boolean, message: String?, saveFailed: Boolean,
    onPosition: (String, Long, Long, Boolean) -> Unit, onSelect: (Int) -> Unit, onClose: () -> Unit,
    onLeaveUnsaved: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val device = LocalAppDeviceProfile.current
    var failure by remember(video.media) { mutableStateOf<String?>(null) }
    var controls by remember { mutableStateOf(true) }
    DisposableEffect(activity, device.isTv) {
        val orientation = activity?.requestedOrientation
        if (!device.isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { if (!device.isTv && orientation != null) activity.requestedOrientation = orientation }
    }
    LaunchedEffect(device.isTv) { if (device.isTv) releaseImageMemoryForPlayback(context) }
    PlayerSystemBarsEffect(activity, immersive = true, controlsVisible = controls, isTv = device.isTv)
    val leave = { if (!busy) onClose() }
    Dialog(onDismissRequest = leave, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        CoverScreenWithDialogWindow()
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            PlayerAccentScope {
                PlayerSurface(stream = video.media.stream, subtitles = video.media.subtitles, skip = null,
                    seriesTitle = video.title, episodeTitle = video.unit.title, artworkUrl = null, animeId = null,
                    provider = "extension", category = if (video.result.sources[video.selected].audio == com.anilili.data.extensions.SourceVideoAudio.DUB) "dub" else "sub",
                    episode = video.unit.unitId, startPositionMs = video.startMs,
                    onEnded = { SleepTimer.consumeEpisodeEnd() }, onError = { error, _, _ -> failure = error.withCode() },
                    hasNextEpisode = false, hasPreviousEpisode = false, isFullscreen = true,
                    onToggleFullscreen = leave, modifier = Modifier.fillMaxSize(), allowStallFailover = false,
                    sourceProxyKey = video.media.session.key, onControlsVisibilityChanged = { controls = it },
                    onProgress = { url, position, duration -> onPosition(url, position, duration, false) },
                    onFinalProgress = { url, position, duration -> onPosition(url, position, duration, true) },
                    sourceOptions = video.result.sources.mapIndexed { index, source -> PlayerSourceOption("source-$index",
                        source.label ?: source.quality ?: "Source ${index + 1}",
                        if (sourceVideoSupported(source)) listOfNotNull(source.quality, source.audioLanguage, source.audio.name.lowercase()).distinct().joinToString(" · ")
                        else "Unsupported video format or subtitle timing",
                        index == video.selected, !busy && sourceVideoSupported(source), { onSelect(index) }) })
            }
            Column(Modifier.align(Alignment.TopEnd).padding(16.dp).widthIn(max = 360.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                (message ?: failure)?.let { Text(it, Modifier.background(Color.Black.copy(alpha = .85f)).padding(12.dp), color = Color.White) }
                if (saveFailed) {
                    MidnightQuietAction("Retry save and close", leave, enabled = !busy)
                    MidnightQuietAction("Leave without saving this position", onLeaveUnsaved, enabled = !busy)
                }
            }
            if (!device.isTv || failure != null || saveFailed) TextButton(onClick = leave, enabled = !busy,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp)) { Text("Back", color = Color.White) }
        }
    }
}

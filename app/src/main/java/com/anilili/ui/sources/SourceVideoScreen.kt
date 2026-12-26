package com.anilili.ui.sources

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.SourceMediaItem
import com.anilili.data.privacy.IncognitoMode
import com.anilili.playback.SleepTimer
import com.anilili.playback.SourceVideoState
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.dialogs.*
import com.anilili.ui.watch.*

@Composable
internal fun SourceVideoScreen(video: SourceVideoState, busy: Boolean, message: String?, saveFailed: Boolean,
    onPosition: (String, Long, Long, Boolean) -> Unit, onSelect: (Int) -> Unit, onClose: () -> Unit,
    onLeaveUnsaved: () -> Unit, onEpisode: (com.anilili.data.extensions.SourceMediaUnit, Boolean) -> Unit,
    episodes: List<com.anilili.data.extensions.SourceMediaUnit>, inPictureInPicture: Boolean,
    onPictureInPictureReadyChanged: (Boolean) -> Unit, libraryItem: SourceMediaItem? = null) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val device = LocalAppDeviceProfile.current
    val variants by video.result.available.collectAsState()
    val captions by video.media.subtitleUpdates.collectAsState()
    val resolution by video.result.resolutionStatus.collectAsState()
    var failure by remember(video.media) { mutableStateOf<String?>(null) }
    var controls by remember { mutableStateOf(true) }
    var episodePicker by remember(video.unit.ref) { mutableStateOf(false) }
    DisposableEffect(video.media) {
        onPictureInPictureReadyChanged(true)
        onDispose { onPictureInPictureReadyChanged(false) }
    }
    LaunchedEffect(inPictureInPicture) { if (inPictureInPicture) episodePicker = false }
    DisposableEffect(activity, device.isTv) {
        val orientation = activity?.requestedOrientation
        if (!device.isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose { if (!device.isTv && orientation != null) activity.requestedOrientation = orientation }
    }
    LaunchedEffect(device.isTv) { if (device.isTv) releaseImageMemoryForPlayback(context) }
    PlayerSystemBarsEffect(activity, immersive = true, controlsVisible = controls && !inPictureInPicture, isTv = device.isTv)
    val leave = { if (!busy) onClose() }
    BackHandler(enabled = !inPictureInPicture, onBack = leave)
    val incognito by IncognitoMode.active.collectAsState()
    val privateSession = video.privateSession || incognito
    val labels = remember(video.unit, video.next, privateSession) { moviePlayerNavigation(video.unit, video.next, privateSession) }
    val item = moviePlayerLibraryItem(libraryItem, video.unit, video.result.authority, video.account.profileId, privateSession)
    var libraryOpen by remember(video.unit, item, inPictureInPicture) { mutableStateOf(false) }
    val openLibrary: (() -> Unit)? = if (item != null && !busy && !saveFailed && !inPictureInPicture) {
        { libraryOpen = true }
    } else null
    if (libraryOpen && item != null) {
        SourceLibraryControl(video.result.authority.installation, item, !busy && !saveFailed, video.account,
            onPickerDismiss = { libraryOpen = false })
    }
    val audio = remember(video.unit, variants, video.selected, video.requestedQuality) {
        if (video.unit.isMovieOrTv) moviePlayerAudio(variants, video.selected, video.requestedQuality) else null
    }
    CompositionLocalProvider(
        LocalPlayerInPictureInPicture provides inPictureInPicture,
        LocalPlayerNavigationLabels provides labels,
        LocalPlayerLibrary provides openLibrary,
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            PlayerAccentScope {
            key(video.unit.ref) {
                PlayerSurface(stream = video.media.stream, subtitles = captions, skip = null,
                    seriesTitle = video.title, episodeTitle = moviePlayerTitle(video.unit, video.title),
                    pauseDescription = if (video.unit.isMovieOrTv) video.unit.description.orEmpty() else "",
                    artworkUrl = null, animeId = null,
                    onAddToList = openLibrary,
                    audioSwitch = audio?.switch?.takeUnless { busy },
                    onAudioSwitch = { choice ->
                        if (!busy && audio != null && choice == audio.switch.other) onSelect(audio.otherIndex)
                    },
                    provider = "extension", category = if (variants[video.selected].audio == com.anilili.data.extensions.SourceVideoAudio.DUB) "dub" else "sub",
                    episode = video.unit.ordinal.orEmpty(), startPositionMs = video.startMs,
                    autoAdvanced = video.autoAdvanced,
                    initialPlayWhenReady = video.resumePlayWhenReady,
                    isLoadingSources = resolution == com.anilili.data.extensions.SourceResolutionStatus.RESOLVING,
                    onEnded = { SleepTimer.consumeEpisodeEnd() }, onError = { error, _, _ -> failure = error.withCode() },
                    hasNextEpisode = video.next != null, hasPreviousEpisode = video.previous != null, isFullscreen = true,
                    onNextEpisode = { video.next?.let { onEpisode(it, false) } },
                    onAutoAdvance = { if (!episodePicker && !libraryOpen) video.next?.let { onEpisode(it, true) } },
                    onPreviousEpisode = video.previous?.let { previous -> { onEpisode(previous, false) } },
                    nextSeasonLabel = video.next?.season?.takeIf { it != video.unit.season }?.let { "Season $it" },
                    nextEpisodeIndex = null,
                    onShowEpisodePicker = if (episodes.size > 1) fun() { episodePicker = true } else null,
                    onToggleFullscreen = leave, modifier = Modifier.fillMaxSize(), allowStallFailover = false,
                    sourceProxyKey = video.media.session.key, onControlsVisibilityChanged = { controls = it },
                    notificationRoute = com.anilili.ui.nav.Routes.SOURCE_VIDEO,
                    onProgress = { url, position, duration -> onPosition(url, position, duration, false) },
                    onFinalProgress = { url, position, duration -> onPosition(url, position, duration, true) },
                    sourceOptions = variants.mapIndexed { index, source -> PlayerSourceOption("source-$index",
                        source.label ?: source.quality ?: "Source ${index + 1}",
                        when {
                            !sourceVideoSupported(source) -> "Unsupported video format or subtitle timing"
                            video.unit.isMovieOrTv -> moviePlayerSourceDetail(source)
                            else -> listOfNotNull(source.quality, source.audioLanguage, source.audio.name.lowercase()).distinct().joinToString(" · ")
                        },
                        index == video.selected, !busy && sourceVideoSupported(source), { onSelect(index) }) })
            }
            }
            if (!inPictureInPicture) Column(Modifier.align(Alignment.TopEnd).padding(16.dp).widthIn(max = 360.dp)) {
                if (busy || controls && resolution == com.anilili.data.extensions.SourceResolutionStatus.RESOLVING)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                (message ?: failure ?: if (controls && resolution == com.anilili.data.extensions.SourceResolutionStatus.PARTIAL_FAILURE)
                    "Some sources could not finish loading. Available sources are still playable." else null)
                    ?.let { Text(it, Modifier.background(Color.Black.copy(alpha = .85f)).padding(12.dp), color = Color.White) }
                if (saveFailed) {
                    MidnightQuietAction("Retry save and close", leave, enabled = !busy)
                    MidnightQuietAction("Leave without saving this position", onLeaveUnsaved, enabled = !busy)
                }
            }
            if (!inPictureInPicture && (!device.isTv || failure != null || saveFailed)) TextButton(onClick = leave, enabled = !busy,
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp)) { Text("Back", color = Color.White) }
        }
    }
    if (episodePicker && !inPictureInPicture) ReaderChapterPicker(episodes, video.unit,
        { unit -> episodePicker = false; if (!busy) onEpisode(unit, false) }, { episodePicker = false }, title = "Episodes")
}

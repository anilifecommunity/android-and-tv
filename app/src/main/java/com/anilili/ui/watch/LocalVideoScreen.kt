package com.anilili.ui.watch

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.anilili.data.model.StreamItem
import com.anilili.errors.AnililiFailure
import com.anilili.playback.PlaybackService
import com.anilili.playback.SleepTimer
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.focusFill
import com.anilili.ui.adaptive.rememberFocusFill
import com.anilili.ui.nav.Routes
import com.anilili.ui.nav.localVideoTitle
import com.anilili.ui.nav.localVideoUri

/** Reuses the native player without inventing a title, tracker binding or episode history. */
@Composable
internal fun LocalVideoScreen(uri: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val device = LocalAppDeviceProfile.current
    val accepted = remember(context, uri) { localVideoUri(context, uri, "video/*") }
    val stream = remember(accepted) {
        accepted?.let { StreamItem(it, "mp4", "Local", null, null, true, null, null) }
    }
    var failure by remember(uri) { mutableStateOf<AnililiFailure?>(null) }
    var chromeVisible by remember(uri) { mutableStateOf(true) }
    val leave = { PlaybackService.pauseActivePlayback(); onBack() }
    BackHandler(onBack = leave)
    DisposableEffect(activity, device.isTv) {
        val orientation = activity?.requestedOrientation
        if (!device.isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            PlaybackService.pauseActivePlayback()
            if (!device.isTv && orientation != null) activity.requestedOrientation = orientation
        }
    }
    LaunchedEffect(device.isTv) {
        if (device.isTv) releaseImageMemoryForPlayback(context)
    }
    PlayerSystemBarsEffect(activity, immersive = true, controlsVisible = chromeVisible, isTv = device.isTv)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            accepted == null -> DownloadMessage("Cannot open video", "Choose a video file from shared storage.")
            failure != null -> DownloadMessage("Could not play video", failure?.withCode().orEmpty())
            stream != null -> PlayerAccentScope {
                PlayerSurface(
                    stream = stream,
                    subtitles = emptyList(),
                    skip = null,
                    seriesTitle = localVideoTitle(uri),
                    episodeTitle = "Local video",
                    artworkUrl = null,
                    animeId = null,
                    provider = "local:file",
                    category = "",
                    episode = "",
                    onEnded = { SleepTimer.consumeEpisodeEnd() },
                    onError = { error, _, _ -> failure = error },
                    hasNextEpisode = false,
                    hasPreviousEpisode = false,
                    modifier = Modifier.fillMaxSize(),
                    isFullscreen = true,
                    onToggleFullscreen = if (device.isTv) null else leave,
                    onControlsVisibilityChanged = { chromeVisible = it },
                    notificationRoute = Routes.localVideo(uri),
                    allowStallFailover = false,
                )
            }
        }
        if (!device.isTv || accepted == null || failure != null) {
            val backFocus = rememberFocusFill()
            IconButton(
                onClick = leave,
                colors = backFocus.iconButtonColors(IconButtonDefaults.iconButtonColors()),
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp)
                    .focusFill(backFocus, CircleShape),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = backFocus.content(Color.White))
            }
        }
    }
}

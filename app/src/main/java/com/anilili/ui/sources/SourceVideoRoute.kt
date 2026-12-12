package com.anilili.ui.sources

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.anilili.data.AppGraph

/** The route is constant: source locators and credentials remain in the guarded process session. */
@Composable
internal fun SourceVideoRoute(onBack: () -> Unit, inPictureInPicture: Boolean,
    onPictureInPictureReadyChanged: (Boolean) -> Unit) {
    val resume by AppGraph.sourceVideoPlayback.state.collectAsState()
    val installation = resume?.video?.result?.authority?.installation
    LaunchedEffect(installation?.ownerKey) { if (installation == null) onBack() }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (installation != null) key(installation.ownerKey, installation.lifecycle) {
            SourceBrowseDialog(installation, onBack, playbackOnly = true, inPictureInPicture = inPictureInPicture,
                onPictureInPictureReadyChanged = onPictureInPictureReadyChanged)
        }
    }
}

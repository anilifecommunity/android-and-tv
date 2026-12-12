package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.anilili.data.AppGraph
import com.anilili.data.device.hasConservativeMemoryBudget
import com.anilili.data.reading.*
import com.anilili.ui.dialogs.MidnightQuietAction

/** The same owned page/decoder leases as the image reader, composed only for nearby novel items. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NovelIllustrationView(images: SourceImageReaderState, page: Int, alt: String, initialFraction: Double,
    preferences: ReaderPreferences, paused: Boolean, controlsVisible: Boolean, focusRequested: Boolean, modifier: Modifier,
    onPosition: (Double?) -> Unit, onTurn: (Int) -> Boolean, onAction: (ReaderTapAction) -> Unit) {
    var retry by remember(images, page) { mutableIntStateOf(0) }
    var error by remember(images, page) { mutableStateOf(false) }
    var loading by remember(images, page) { mutableStateOf(true) }
    var fraction by remember(images, page) { mutableDoubleStateOf(initialFraction) }
    var view by remember(images, page) { mutableStateOf<SourcePageView?>(null) }
    val currentPosition by rememberUpdatedState(onPosition)
    val currentTurn by rememberUpdatedState(onTurn)
    val currentAction by rememberUpdatedState(onAction)
    val background = novelReaderBackground(preferences).toArgb()
    LaunchedEffect(view, focusRequested) { if (focusRequested && !paused) view?.requestFocus() }
    Column(modifier) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (!paused) key(images, page, retry) {
                AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
                    SourcePageView(context, open = { width, height ->
                        // Reserve transition headroom within the existing reader allowance.
                        val budget = sourceTileMemoryBudget(Runtime.getRuntime().maxMemory(), AppGraph.isTv,
                            hasConservativeMemoryBudget(context), width, height, slots = 2) / 2
                        SourceTiledPage.open(images.loadPage(page), budget)
                    }, verify = { images.verifyPage(page) }, initialFraction = fraction,
                        position = { fraction = it; currentPosition(it) }, turn = { currentTurn(it) },
                        failed = { error = true; loading = false; currentPosition(null) }, initialPreferences = preferences,
                        loading = { loading = it; if (it) currentPosition(null) },
                        menu = { currentAction(ReaderTapAction.toggleMenu) },
                        action = { action -> when (action) {
                            ReaderTapAction.prevPage, ReaderTapAction.scrollUp -> currentTurn(-1)
                            ReaderTapAction.nextPage, ReaderTapAction.scrollDown -> currentTurn(1)
                            else -> currentAction(action)
                        }; Unit }
                    ).also { view = it; if (alt.isNotBlank()) it.contentDescription = "$alt. ${it.contentDescription}" }
                }, update = { it.configure(preferences, background) }, onRelease = {
                    if (view === it) view = null
                    it.dispose()
                })
            }
            if (!paused && loading && !error) CircularProgressIndicator(Modifier.align(Alignment.Center))
            if (error) Column(Modifier.align(Alignment.Center).padding(16.dp)) {
                Text("This illustration could not be loaded.")
                MidnightQuietAction("Retry illustration", { error = false; loading = true; retry++ })
            }
        }
        if (alt.isNotBlank()) Text(alt, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
        if (controlsVisible) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val enabled = !paused && !loading && !error && view != null
            MidnightQuietAction("Fit illustration", { view?.fit(false) }, enabled = enabled)
            MidnightQuietAction("Fit width", { view?.fit(true) }, enabled = enabled)
            MidnightQuietAction("Zoom out", { view?.zoom(1 / 1.5) }, enabled = enabled)
            MidnightQuietAction("Zoom in", { view?.zoom(1.5) }, enabled = enabled)
        }
    }
}

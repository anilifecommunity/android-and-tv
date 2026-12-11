package com.anilili.data.reading

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay

/** A moving viewport never cancels a decode; finish it, then catch up to the latest visible band. */
internal suspend fun refineSourceViewports(requests: ReceiveChannel<SourceTileViewport>,
    wanted: (SourceTileViewport) -> List<SourceTileBounds>, refine: suspend (SourceTileBounds) -> Unit,
    publish: suspend (SourceTileViewport, List<SourceTileBounds>) -> Unit) {
    for (request in requests) {
        delay(40)
        var latest = request
        while (true) {
            while (true) { latest = requests.tryReceive().getOrNull() ?: break }
            val specs = wanted(latest)
            publish(latest, specs)
            var moved = false
            for (spec in specs) {
                refine(spec)
                var next: SourceTileViewport? = null
                while (true) { next = requests.tryReceive().getOrNull() ?: break }
                if (next != null) { latest = next; moved = true; break }
            }
            if (!moved && specs.isNotEmpty()) publish(latest, specs)
            if (!moved) break
        }
    }
}

package com.anilili.ui.home

/** Logical catalogue indices, excluding section headers; no request before a card is visible. */
internal fun catalogueNearEnd(lastVisible: Int, count: Int, prefetch: Int = 3): Boolean =
    lastVisible >= 0 && count > 0 && prefetch > 0 && lastVisible >= count - prefetch

internal fun expandedHomeChunkCount(count: Int, columns: Int): Int {
    require(count >= 0 && columns > 0)
    return count / columns + if (count % columns == 0) 0 else 1
}

internal fun expandedHomeChunkKey(row: HomeRow, firstMediaId: Int) = "home-grid:${row.key}:$firstMediaId"
internal fun expandedHomeFooterKey(row: HomeRow) = "home-more:${row.key}"

internal fun homeRowForViewportKey(key: Any): HomeRow? {
    val text = key as? String ?: return null
    HomeRow.fromKey(text)?.let { return it }
    val parts = text.split(':')
    return when {
        parts.size == 3 && parts[0] == "home-grid" && parts[2].toIntOrNull() != null -> HomeRow.fromKey(parts[1])
        parts.size == 2 && parts[0] == "home-more" -> HomeRow.fromKey(parts[1])
        else -> null
    }
}

/** Hero + headers + the one expanded catalogue's lazy chunks/footer, in the viewer's order. */
internal fun homeRowListIndex(rows: List<HomeRow>, target: HomeRow, expanded: HomeRow?, count: Int, columns: Int): Int? {
    if (target !in rows) return null
    var index = 1
    for (row in rows) {
        if (row == target) return index
        index++
        if (row == expanded && count > 0) index += expandedHomeChunkCount(count, columns) + 1
    }
    return null
}

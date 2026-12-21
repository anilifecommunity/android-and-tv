package com.anilili.data.settings

import com.anilili.data.extensions.EXTENSION_HASH

/** Catalogue presentation only: never grants installation, execution or playback authority. */
internal fun decodeSourceHomeChoices(raw: String?): Map<ContentMode, String> = runCatching {
    if (raw.isNullOrEmpty()) return emptyMap()
    require(raw.length <= 256)
    val rows = raw.split(',')
    require(rows.size <= ContentMode.entries.size)
    rows.associate { row ->
        val pair = row.split(':')
        require(pair.size == 2 && EXTENSION_HASH.matches(pair[1]))
        val mode = ContentMode.entries.single { it.storedValue == pair[0] }
        mode to pair[1]
    }.also { require(it.size == rows.size) }
}.getOrDefault(emptyMap())

internal fun encodeSourceHomeChoices(choices: Map<ContentMode, String>): String =
    ContentMode.entries.mapNotNull { mode -> choices[mode]?.let { owner ->
        require(EXTENSION_HASH.matches(owner))
        "${mode.storedValue}:$owner"
    } }.joinToString(",")

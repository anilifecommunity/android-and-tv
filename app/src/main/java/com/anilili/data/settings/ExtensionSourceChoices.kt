package com.anilili.data.settings

import com.anilili.data.extensions.EXTENSION_HASH

internal data class ExtensionSourceChoices(val disabled: Set<String>, val priority: List<String>)

/** Corrupt choices fail closed; dropping malformed disabled IDs could reactivate a source. */
internal fun decodeExtensionSourceChoices(disabled: String?, priority: String?): ExtensionSourceChoices? = runCatching {
    fun keys(raw: String?, limit: Int): List<String> {
        require(raw == null || raw.length <= limit * 65)
        if (raw.isNullOrEmpty()) return emptyList()
        return raw.split(',').also { require(it.size <= limit && it.all(EXTENSION_HASH::matches) && it.distinct().size == it.size) }
    }
    ExtensionSourceChoices(keys(disabled, 4096).toSet(), keys(priority, 128))
}.getOrNull()

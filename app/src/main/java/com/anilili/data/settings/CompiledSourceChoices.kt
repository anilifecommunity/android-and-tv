package com.anilili.data.settings

import com.anilili.data.extensions.EXTENSION_HASH
import com.anilili.data.extensions.MAX_EXTENSION_INTEGER

internal data class CompiledSourceChoice(val installed: Boolean = true, val lifecycle: Long = 1) {
    init { require(lifecycle in 1..MAX_EXTENSION_INTEGER) }
}

/** Exceptions to the reviewed bundled defaults; never package/code/credential approval. */
internal class CompiledSourceChoices(entries: Map<String, CompiledSourceChoice> = emptyMap()) {
    val entries: Map<String, CompiledSourceChoice> = java.util.Collections.unmodifiableMap(entries.toMap())
    init { require(this.entries.size <= 4096 && this.entries.keys.all(EXTENSION_HASH::matches)) }
    fun choice(owner: String): CompiledSourceChoice {
        require(EXTENSION_HASH.matches(owner))
        return entries[owner] ?: CompiledSourceChoice()
    }
    fun change(owner: String, installed: Boolean, expectedLifecycle: Long): CompiledSourceChoices {
        val before = choice(owner)
        check(before.lifecycle == expectedLifecycle) { "Bundled source choice changed" }
        if (before.installed == installed) return this
        check(before.lifecycle < MAX_EXTENSION_INTEGER) { "Bundled source lifecycle limit" }
        return CompiledSourceChoices(entries + (owner to CompiledSourceChoice(installed, before.lifecycle + 1)))
    }
    override fun equals(other: Any?) = other is CompiledSourceChoices && entries == other.entries
    override fun hashCode() = entries.hashCode()
    override fun toString() = "CompiledSourceChoices"
}

/** Missing is the approved default; malformed authority choices stay unavailable until recovered. */
internal fun decodeCompiledSourceChoices(raw: String?): CompiledSourceChoices? = runCatching {
    if (raw.isNullOrEmpty()) return CompiledSourceChoices()
    require(raw.length <= 4096 * 96)
    val rows = raw.split(',').also { require(it.size <= 4096) }
    val values = rows.associate { row ->
        val parts = row.split(':')
        require(parts.size == 3 && EXTENSION_HASH.matches(parts[0]) && parts[1] in setOf("0", "1"))
        val lifecycle = requireNotNull(parts[2].toLongOrNull())
        require(lifecycle.toString() == parts[2])
        parts[0] to CompiledSourceChoice(parts[1] == "1", lifecycle)
    }
    require(values.size == rows.size)
    CompiledSourceChoices(values)
}.getOrNull()

internal fun encodeCompiledSourceChoices(choices: CompiledSourceChoices): String = choices.entries.toSortedMap()
    .entries.joinToString(",") { (owner, choice) -> "$owner:${if (choice.installed) 1 else 0}:${choice.lifecycle}" }

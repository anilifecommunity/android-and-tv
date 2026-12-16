package com.anilili.data.extensions

import com.anilili.data.ProviderCatalog
import com.anilili.data.model.MediaKind
import com.anilili.data.settings.ContentSelection

internal enum class SourceCategory(val label: String) { STREAMING("Streaming"), MANGA("Manga"), NOVEL("Novel") }

internal data class SourceOffer(val repository: ExtensionRepositoryRecord, val source: ExtensionPackage, val stale: Boolean, val signingKeyId: String)

internal data class SourceInventoryItem(
    val key: String,
    val name: String,
    val builtIn: String? = null,
    val installation: InstalledExtensionSource? = null,
    val offers: List<SourceOffer> = emptyList(),
) {
    val kinds: Set<MediaKind> = if (builtIn != null) setOf(MediaKind.ANIME) else offers.flatMap { it.source.contentKinds }.toSet()
    private val searchable = (listOf(name, builtIn.orEmpty(), installation?.identity.orEmpty())
        + offers.flatMap { listOf(it.repository.displayName, it.repository.trust.baseUrl, it.source.identity) +
            it.source.humanLanguages + it.source.capabilities }).joinToString("\n")

    fun supportsContent(selection: ContentSelection) = kinds.isEmpty() || kinds.any { it in selection.kinds }

    fun matches(category: SourceCategory, query: String, installedOnly: Boolean, language: String): Boolean {
        val categoryMatch = kinds.isEmpty() || when (category) {
            SourceCategory.STREAMING -> kinds.any { it in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) }
            SourceCategory.MANGA -> kinds.any { it in setOf(MediaKind.MANGA, MediaKind.COMIC) }
            SourceCategory.NOVEL -> MediaKind.NOVEL in kinds
        }
        return categoryMatch && (!installedOnly || builtIn != null || installation != null)
            && (language.isEmpty() || offers.any { language in it.source.humanLanguages })
            && (query.isBlank() || searchable.contains(query.trim(), ignoreCase = true))
    }
}

/** Only reviewed aliases group offers. Names, hostnames and equal code hashes never grant equivalence. */
internal fun sourceInventory(cached: List<CachedExtensionRepository>, installed: List<InstalledExtensionSource>,
    aliases: Map<String, String>, hideAdult: Boolean): List<SourceInventoryItem> {
    fun owner(base: String, identity: String): String {
        var key = extensionSourceOfferKey(base, identity)
        val visited = mutableSetOf<String>()
        repeat(64) {
            require(visited.add(key)) { "Source alias cycle" }
            key = aliases[key]?.also { require(EXTENSION_HASH.matches(it)) } ?: return key
        }
        error("Source alias chain limit")
    }
    val offers = cached.flatMap { repo -> repo.feed.packages.map { SourceOffer(repo.repository, it, repo.stale, repo.feed.keyId) } }
        .groupBy { owner(it.repository.trust.baseUrl, it.source.identity) }
    val installations = installed.filter { it.active }.associateBy { it.ownerKey }
    val builtIns = ProviderCatalog.selectableProviders(hideAdult).map {
        SourceInventoryItem("builtin:$it", ProviderCatalog.label(it), builtIn = it)
    }
    val extensions = (offers.keys + installations.keys).mapNotNull { key ->
        val choices = offers[key].orEmpty()
        val installation = installations[key]
        if (hideAdult && choices.isNotEmpty() && choices.all { it.source.visibility == "adult" }) return@mapNotNull null
        val name = if (hideAdult && choices.isEmpty()) "Installed source (metadata unavailable)"
            else installation?.name ?: choices.first().source.name
        SourceInventoryItem(key, name, installation = installation, offers = choices)
    }
    return builtIns + extensions.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}

/** A possible duplicate is a review suggestion, never identity or publisher approval. */
internal fun possibleSourceDuplicates(items: List<SourceInventoryItem>): Map<String, List<SourceInventoryItem>> {
    val groups = mutableMapOf<Triple<String, String, String>, MutableMap<String, SourceInventoryItem>>()
    for (item in items) for (offer in item.offers) {
        val key = Triple(offer.source.engine, offer.source.sourceId, offer.source.code.sha256)
        groups.getOrPut(key) { linkedMapOf() }[item.key] = item
    }
    val result = mutableMapOf<String, MutableMap<String, SourceInventoryItem>>()
    for (group in groups.values.filter { it.size > 1 }) for ((key, _) in group) {
        val alternatives = result.getOrPut(key) { linkedMapOf() }
        group.filterKeys { it != key }.forEach { (id, value) -> alternatives[id] = value }
    }
    return result.mapValues { it.value.values.toList() }
}

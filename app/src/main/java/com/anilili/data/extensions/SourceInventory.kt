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
    val native: NativeInstalledPackage? = null,
    val nativeAlternatives: List<NativeInstalledPackage> = emptyList(),
    val compiled: CompiledSourceInventory? = null,
) {
    val kinds: Set<MediaKind> = compiled?.source?.contentKinds ?: native?.source?.contentKinds ?: if (builtIn != null) setOf(MediaKind.ANIME) else offers.flatMap { it.source.contentKinds }.toSet()
    val languages: List<String> = (offers.flatMap { it.source.humanLanguages } + native?.source?.humanLanguages.orEmpty()
        + compiled?.source?.humanLanguages.orEmpty()).distinct()
    private val searchable = (listOf(name, builtIn.orEmpty(), installation?.identity.orEmpty())
        + offers.flatMap { listOf(it.repository.displayName, it.repository.trust.baseUrl, it.source.identity) +
            it.source.humanLanguages + it.source.capabilities } + listOfNotNull(native?.parent?.repositoryUrl)
        + native?.source?.humanLanguages.orEmpty() + native?.source?.capabilities.orEmpty()
        + nativeAlternatives.map { it.parent.repositoryUrl } + compiled?.source?.let {
            listOf(it.identity, "Kotatsu", KOTATSU_SOURCE_ORIGIN) + it.humanLanguages + it.capabilities
        }.orEmpty()).joinToString("\n")

    fun supportsContent(selection: ContentSelection) = kinds.isEmpty() || kinds.any { it in selection.kinds }

    fun matches(category: SourceCategory, query: String, installedOnly: Boolean, language: String): Boolean {
        val categoryMatch = kinds.isEmpty() || when (category) {
            SourceCategory.STREAMING -> kinds.any { it in setOf(MediaKind.ANIME, MediaKind.MOVIE, MediaKind.TV) }
            SourceCategory.MANGA -> kinds.any { it in setOf(MediaKind.MANGA, MediaKind.COMIC) }
            SourceCategory.NOVEL -> MediaKind.NOVEL in kinds
        }
        return categoryMatch && (!installedOnly || builtIn != null || installation != null)
            && (language.isEmpty() || language in languages)
            && (query.isBlank() || searchable.contains(query.trim(), ignoreCase = true))
    }
}

/** Only reviewed aliases group offers. Names, hostnames and equal code hashes never grant equivalence. */
internal fun sourceInventory(cached: List<CachedExtensionRepository>, installed: List<InstalledExtensionSource>,
    aliases: Map<String, String>, hideAdult: Boolean, native: List<NativeInstalledPackage> = emptyList(),
    nativeAliases: Map<String, String> = emptyMap(), compiled: List<CompiledSourceInventory> = emptyList()): List<SourceInventoryItem> {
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
    val nativeSources = native.filter { it.installation.active && (!hideAdult || it.source.visibility != "adult") }.associateBy { it.installation.ownerKey }
    val nativeItems = nativeSources.values.groupBy { member ->
        val primary = nativeAliases[member.installation.ownerKey]?.let(nativeSources::get)
        if (primary != null && primary.installation.ownerKey !in nativeAliases && nativeDuplicateSignature(primary) != null
            && nativeDuplicateSignature(primary) == nativeDuplicateSignature(member)) primary.installation.ownerKey else member.installation.ownerKey
    }.map { (key, members) ->
        val primary = requireNotNull(nativeSources[key])
        SourceInventoryItem(key, primary.source.name, installation = primary.installation, native = primary,
            nativeAlternatives = members.filter { it.installation.ownerKey != key })
    }
    val compiledItems = compiled.filter { !hideAdult || it.source.visibility != "adult" }.map {
        SourceInventoryItem(it.source.ownerKey, it.source.name, installation = it.installation, compiled = it)
    }
    return builtIns + (extensions + nativeItems + compiledItems).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}

/** A possible duplicate is a review suggestion, never identity or publisher approval. */
internal fun possibleSourceDuplicates(items: List<SourceInventoryItem>): Map<String, List<SourceInventoryItem>> {
    val groups = mutableMapOf<Triple<String, String, String>, MutableMap<String, SourceInventoryItem>>()
    for (item in items) for (offer in item.offers) {
        val key = Triple(offer.source.engine, offer.source.sourceId, offer.source.code.sha256)
        groups.getOrPut(key) { linkedMapOf() }[item.key] = item
    }
    for (item in items) item.native?.let { native -> nativeDuplicateSignature(native)?.let { signature ->
        groups.getOrPut(Triple(native.source.engine, "native", signature)) { linkedMapOf() }[item.key] = item
    } }
    val result = mutableMapOf<String, MutableMap<String, SourceInventoryItem>>()
    for (group in groups.values.filter { it.size > 1 }) for ((key, _) in group) {
        val alternatives = result.getOrPut(key) { linkedMapOf() }
        group.filterKeys { it != key }.forEach { (id, value) -> alternatives[id] = value }
    }
    return result.mapValues { it.value.values.toList() }
}

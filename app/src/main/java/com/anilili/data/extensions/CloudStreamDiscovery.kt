package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType

/** Called only inside the approved host scope. No executable objects escape discovery. */
internal fun describeCloudStreamSources(code: NativePackageCode, providers: List<MainAPI>, settings: Boolean,
    discriminators: Map<String, String>): List<NativeSourceDescription> = discoverCloudStreamSources(code, providers, settings).finish(discriminators)

/** Bounded public snapshots only: the choice dialog must never retain SDK providers or private contexts. */
internal class NativeDiscoveryDraft internal constructor(private val code: NativePackageCode, sources: List<NativeSourceDescription>) {
    val sources = sources.toList()
    val requiredChoices: Set<String> = this.sources.filter { it.selector is NativeCloudStreamSelector }
        .groupBy { it.selector.className }.values.filter { it.size > 1 }
        .flatMap { group -> group.map { it.selector.fingerprint } }.toSet()
    init {
        require(this.sources.size in 1..128)
        require(this.sources.map { it.selector.fingerprint }.distinct().size == this.sources.size) { "Native registrations cannot be distinguished" }
    }
    fun finish(discriminators: Map<String, String>): List<NativeSourceDescription> {
        require(discriminators.size <= 128 && discriminators.keys == requiredChoices) { "Native identity choices no longer match discovery" }
        val result = sources.map { source ->
            NativeSourceDescription(source.packageKey, discriminators[source.selector.fingerprint], source.selector, source.nativeVersion,
                source.contentKinds, source.humanLanguages, source.capabilities, source.visibility, source.nativeVersionName)
        }
        NativeProfileDiscovery("validation", code, 0, result)
        return result
    }
    override fun toString() = "NativeDiscoveryDraft"
}

internal fun discoverCloudStreamSources(code: NativePackageCode, providers: List<MainAPI>, settings: Boolean): NativeDiscoveryDraft {
    require(code.engine == "cloudstream")
    require(providers.size in 1..128)
    val sources = providers.map { provider ->
        val selector = NativeCloudStreamSelector(provider.javaClass.name, provider.name,
            extensionSha256(provider.mainUrl.toByteArray(Charsets.UTF_8)))
        val declared = provider.supportedTypes
        val kinds = if (declared == setOf(TvType.Others) && code.isArchiveVideoPackage())
            setOf(MediaKind.MOVIE, MediaKind.TV)
        else declared.map(::cloudStreamKind).toSet()
        NativeSourceDescription(code.packageKey, null, selector, code.nativeVersion, kinds,
            listOf(provider.lang.ifBlank { "und" }), setOf("search", "detail", "episodes", "streams") + if (settings) setOf("settings") else emptySet(),
            if (declared.any { it.name == "NSFW" }) "adult" else "general")
    }
    return NativeDiscoveryDraft(code, sources)
}

// This release declares Others but returns Movie and TV playlists. Only adapt metadata after normal package review.
internal val archiveVideoPackageKey = cloudStreamPackageKey(CLOUDSTREAM_REPOSITORY, "InternetArchiveProvider")

private fun NativePackageCode.isArchiveVideoPackage() =
    explicitIdentity && packageKey == archiveVideoPackageKey && nativeVersion == 1 &&
        artifact.sha256 == "54f3de560bebeff2e4a10d1163f6146313c59061d21c3a230125611f01b531eb"

internal fun cloudStreamKind(type: TvType): MediaKind = when (type) {
    TvType.Anime, TvType.AnimeMovie, TvType.OVA -> MediaKind.ANIME
    TvType.Movie, TvType.Torrent -> MediaKind.MOVIE
    else -> MediaKind.TV
}

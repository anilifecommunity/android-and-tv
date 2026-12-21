package com.anilili.data.extensions

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal enum class SourceMethod(val function: String, val fallback: String? = null) {
    INFO("getInfo"), SETTINGS("getSettings"), HOME("getHome"), HOME_PAGE("getHomePage"),
    POPULAR("popular"), SEARCH("search"), DETAIL("getDetail"), EPISODES("getEpisodes", "getChapters"),
    STREAMS("getVideoSources"), PAGES("getPages"), CHAPTERS("getChapters", "getEpisodes"),
    TEXT("getText", "getChapterContent"), ARTWORK("__compiledArtwork"), FILTERS("getFilters"),
    SELECTED_LINK("__compiledSelectedLink");

    val capability: String? get() = when (this) {
        INFO -> null
        SETTINGS -> "settings"
        HOME, HOME_PAGE, POPULAR, SEARCH, SELECTED_LINK -> "search"
        DETAIL -> "detail"
        EPISODES -> "episodes"
        STREAMS -> "streams"
        PAGES, ARTWORK -> "pages"
        CHAPTERS -> "chapters"
        TEXT -> "text"
        FILTERS -> "filters"
    }
}

internal class SourceMethodUnavailable(val method: SourceMethod) : IllegalStateException("Source method unavailable: ${method.function}")

/** Engine calls retain the controller's installed authority, profile, configuration and route. */
internal sealed class SourceInvocation {
    class Json(val value: JsonElement) : SourceInvocation()
    class NativeImages(val chapter: SourceImageChapter) : SourceInvocation() {
        override fun toString() = "NativeImagesInvocation"
    }
    class Filters(val snapshot: SourceCatalogFilters) : SourceInvocation()
    class NativeVideo(sources: List<SourceVideoSource>) : SourceInvocation() {
        val sources = sources.toList()
        init { require(this.sources.size <= 500 && this.sources.sumOf { it.subtitles.size.toLong() + it.parts.size + it.audioTracks.size } <= 2000) }
        override fun toString() = "NativeVideoInvocation"
    }
}

internal interface SourceSession {
    suspend fun call(method: SourceMethod, arguments: JsonArray = JsonArray(emptyList()), timeoutMillis: Int = 15_000): JsonElement
    suspend fun invoke(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int): SourceInvocation = SourceInvocation.Json(call(method, arguments, timeoutMillis))
    suspend fun invokeFiltered(method: SourceMethod, arguments: JsonArray, timeoutMillis: Int,
        filters: SourceCatalogFilterSelection?): SourceInvocation {
        if (filters != null) throw SourceMethodUnavailable(SourceMethod.FILTERS)
        return invoke(method, arguments, timeoutMillis)
    }
    fun observeVideo(arguments: JsonArray, timeoutMillis: Int): Flow<SourceInvocation> = flow { emit(invoke(SourceMethod.STREAMS, arguments, timeoutMillis)) }
    suspend fun close()
}

/**
 * Preparation must not execute source code or retain live engine work/handles before call.
 * It cleans its own partial failure/cancellation; the controller rechecks authority before call.
 */
internal fun interface SourceSessionFactory {
    suspend fun create(installed: InstalledExtensionPackage, settings: JsonObject): SourceSession
}

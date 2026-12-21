package com.anilili.data.extensions

import java.io.Closeable
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.*
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.*

/** Ephemeral source-owned options, never portable settings, URLs or tracker metadata. */
internal class KotatsuCatalogFilters private constructor(private val installed: CompiledInstalledSource,
    private val capabilities: MangaListFilterCapabilities, private val orders: Set<SortOrder>,
    options: MangaListFilterOptions) : Closeable {
    private val lock = Any()
    private var original: MangaListFilterOptions? = options
    private var authority: SourceResourceAuthority? = null
    private var verify: (suspend () -> Unit)? = null
    private var released: (() -> Unit)? = null
    val generation = UUID.randomUUID().toString()
    val searchWithFiltersSupported get() = capabilities.isSearchWithFiltersSupported
    val schema: SourceSettingsSchema

    init {
        require(orders.isNotEmpty() && orders.size <= 32)
        require(options.availableTags.size <= 2000 && options.availableTags.all { it.source.name == installed.source.metadata.originalName }
            && options.availableTags.map { it.key }.distinct().size == options.availableTags.size)
        val fields = mutableListOf<SourceSetting>()
        fun field(key: String, label: String, type: SourceSettingType, choices: List<SourceSettingOption> = emptyList()) {
            require(choices.size <= 2001 && choices.map { it.value }.distinct().size == choices.size)
            require(choices.all { it.value.length <= 1024 && it.label.length <= 256
                && Charsets.UTF_8.newEncoder().canEncode(it.value + it.label)
                && (it.value + it.label).none { c -> c < ' ' || c == '\u007f' } })
            fields += SourceSetting(key, label, type, if (type == SourceSettingType.MULTI_ENUM) JsonArray(emptyList()) else JsonPrimitive(""), choices)
        }
        fun enums(key: String, label: String, values: Collection<Enum<*>>) {
            if (values.isNotEmpty()) field(key, label, SourceSettingType.MULTI_ENUM,
                values.map { SourceSettingOption(it.name, it.name.lowercase(Locale.ROOT).replace('_', ' ').replaceFirstChar { c -> c.uppercase() }) })
        }
        field("order", "Sort order", SourceSettingType.ENUM,
            listOf(SourceSettingOption("", "Automatic")) + orders.map { SourceSettingOption(it.name, it.name.lowercase(Locale.ROOT).replace('_', ' ')) })
        val tags = options.availableTags.sortedBy { it.title }.map { SourceSettingOption(it.key, it.title) }
        if (tags.isNotEmpty()) {
            field("tags", "Include genres / tags", if (capabilities.isMultipleTagsSupported) SourceSettingType.MULTI_ENUM else SourceSettingType.ENUM,
                if (capabilities.isMultipleTagsSupported) tags else listOf(SourceSettingOption("", "Any")) + tags)
            if (capabilities.isTagsExclusionSupported) field("exclude", "Exclude genres / tags", SourceSettingType.MULTI_ENUM, tags)
        }
        val locales = options.availableLocales.map { SourceSettingOption(it.toLanguageTag(), it.displayName) }.sortedBy { it.label }
        if (locales.isNotEmpty()) {
            field("locale", "Translation language", SourceSettingType.ENUM, listOf(SourceSettingOption("", "Any")) + locales)
            if (capabilities.isOriginalLocaleSupported) field("originalLocale", "Original language", SourceSettingType.ENUM,
                listOf(SourceSettingOption("", "Any")) + locales)
        }
        enums("states", "Publication status", options.availableStates)
        enums("ratings", "Source content labels", options.availableContentRating)
        enums("types", "Format", options.availableContentTypes.filter { it != ContentType.NOVEL })
        enums("demographics", "Demographic", options.availableDemographics)
        if (capabilities.isYearSupported) field("year", "Publication year", SourceSettingType.TEXT)
        if (capabilities.isYearRangeSupported) {
            field("yearFrom", "From year", SourceSettingType.TEXT); field("yearTo", "To year", SourceSettingType.TEXT)
        }
        if (capabilities.isAuthorSearchSupported) field("author", "Author", SourceSettingType.TEXT)
        require(fields.sumOf { it.options.size } <= 5000
            && fields.sumOf { field -> field.options.sumOf { (it.value + it.label).toByteArray(Charsets.UTF_8).size.toLong() } } <= 512 * 1024)
        schema = SourceSettingsSchema(fields, 0)
    }

    fun belongsTo(other: CompiledInstalledSource) = installed.profileId == other.profileId && installed.installation == other.installation
        && installed.authoritySha256 == other.authoritySha256 && installed.configurationRevision == other.configurationRevision

    fun bind(owner: SourceResourceAuthority, verifyCurrent: suspend () -> Unit, onClose: () -> Unit) = synchronized(lock) {
        check(original != null && authority == null && owner.profileId == installed.profileId && owner.installation == installed.installation
            && owner.authoritySha256 == installed.authoritySha256)
        authority = owner; verify = verifyCurrent; released = onClose
    }
    fun resources(): SourceResourceAuthority = synchronized(lock) { check(original != null); requireNotNull(authority) }
    suspend fun validate() {
        val callback = synchronized(lock) { check(original != null); requireNotNull(verify) }
        callback(); synchronized(lock) { check(original != null) }
    }

    fun select(values: JsonObject, query: String): SourceCatalogFilterSelection {
        val copied = extensionJson(extensionCanonical(values), 64 * 1024)
        synchronized(lock) { requireNotNull(authority); resolve(copied, query) }
        return SourceCatalogFilterSelection(this, copied)
    }

    fun resolve(api: MangaParser, selection: SourceCatalogFilterSelection, query: String): Pair<SortOrder?, MangaListFilter> = synchronized(lock) {
        require(selection.snapshot === this && api.source.name == installed.source.metadata.originalName
            && api.filterCapabilities == capabilities && api.availableSortOrders == orders) { "Source filter options changed; reload filters" }
        resolve(selection.values, query)
    }

    private fun resolve(values: JsonObject, query: String): Pair<SortOrder?, MangaListFilter> {
        val options = requireNotNull(original) { "Source filters expired; reload filters" }
        require(query.length <= 512 && values.keys.all { key -> schema.fields.any { it.key == key } })
        schema.fields.forEach { field -> values[field.key]?.let { value ->
            when (field.type) {
                SourceSettingType.TEXT -> require(value is JsonPrimitive && value.isString && value.content.length <= 512
                    && Charsets.UTF_8.newEncoder().canEncode(value.content) && value.content.none { it < ' ' || it == '\u007f' })
                SourceSettingType.ENUM -> require(value is JsonPrimitive && value.isString && field.options.any { it.value == value.content })
                SourceSettingType.MULTI_ENUM -> {
                    val items = value.extensionArray(128)
                    require(items.all { it is JsonPrimitive && it.isString && field.options.any { option -> option.value == it.content } }
                        && items.distinct().size == items.size)
                }
                else -> error("Unsupported source filter")
            }
        } }
        fun text(key: String) = values[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        fun names(key: String) = values[key]?.let { if (it is JsonArray) it.map { item -> item.jsonPrimitive.content }.toSet()
            else setOf(it.jsonPrimitive.content).filterTo(mutableSetOf()) { name -> name.isNotEmpty() } }.orEmpty()
        fun year(key: String) = text(key)?.let { value -> require(value.matches(Regex("[1-9][0-9]{0,3}"))); value.toInt() } ?: YEAR_UNKNOWN
        val included = names("tags"); val excluded = names("exclude")
        require(included.intersect(excluded).isEmpty()) { "A tag cannot be included and excluded" }
        val from = year("yearFrom"); val to = year("yearTo"); val exact = year("year")
        require(exact == YEAR_UNKNOWN || from == YEAR_UNKNOWN && to == YEAR_UNKNOWN) { "Choose an exact year or a range" }
        require(from == YEAR_UNKNOWN || to == YEAR_UNKNOWN || from <= to) { "Invalid year range" }
        val filter = MangaListFilter(query = query.takeIf { it.isNotEmpty() },
            tags = options.availableTags.filterTo(mutableSetOf()) { it.key in included },
            tagsExclude = options.availableTags.filterTo(mutableSetOf()) { it.key in excluded },
            locale = options.availableLocales.singleOrNull { it.toLanguageTag() == text("locale") },
            originalLocale = options.availableLocales.singleOrNull { it.toLanguageTag() == text("originalLocale") },
            states = options.availableStates.filterTo(mutableSetOf()) { it.name in names("states") },
            contentRating = options.availableContentRating.filterTo(mutableSetOf()) { it.name in names("ratings") },
            types = options.availableContentTypes.filterTo(mutableSetOf()) { it.name in names("types") },
            demographics = options.availableDemographics.filterTo(mutableSetOf()) { it.name in names("demographics") },
            year = exact, yearFrom = from, yearTo = to, author = text("author"))
        require(query.isEmpty() || capabilities.isSearchSupported) { "This source does not support text search" }
        require(query.isEmpty() || !filter.hasNonSearchOptions() || capabilities.isSearchWithFiltersSupported) {
            "This source supports filters separately from text search"
        }
        return orders.singleOrNull { it.name == text("order") } to filter
    }

    override fun close() {
        val callback = synchronized(lock) { original = null; verify = null; released.also { released = null } }
        callback?.invoke()
    }
    override fun toString() = "OwnedKotatsuCatalogueFilters"
    companion object {
        suspend fun load(installed: CompiledInstalledSource, api: MangaParser): KotatsuCatalogFilters {
            require(api.source.name == installed.source.metadata.originalName)
            return KotatsuCatalogFilters(installed, api.filterCapabilities, api.availableSortOrders.toSet(), api.getFilterOptions())
        }
    }
}

internal class SourceCatalogFilterSelection internal constructor(val snapshot: KotatsuCatalogFilters, val values: JsonObject) {
    val fingerprint = extensionSha256(extensionCanonical(buildJsonArray { add(snapshot.generation); add(values) }))
    override fun toString() = "SourceCatalogFilterSelection"
}

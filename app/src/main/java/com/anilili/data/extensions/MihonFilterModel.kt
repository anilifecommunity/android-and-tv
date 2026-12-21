package com.anilili.data.extensions

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.serialization.json.*

/** Original SDK subclasses remain intact. Only their documented state is edited in the SDK scope. */
internal class MihonFilterModel(private val original: FilterList) {
    private class Binding(val field: SourceSetting, val apply: (JsonElement) -> Unit)
    private val bindings = mutableListOf<Binding>()
    private val restore = mutableListOf<() -> Unit>()
    private val shapeChecks = mutableListOf<() -> Unit>()
    private val exclusions = mutableListOf<Pair<String, String>>()
    val schema: SourceSettingsSchema

    init {
        val visited = Collections.newSetFromMap(IdentityHashMap<Filter<*>, Boolean>())
        var skipped = 0; var nodes = 0
        fun text(value: String): String = value.also {
            require(it.length <= 256 && Charsets.UTF_8.newEncoder().canEncode(it) && it.none { c -> c < ' ' || c == '\u007f' })
        }
        fun label(prefix: String, name: String): String {
            val value = listOf(prefix, name).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Filter" }.take(256)
            return text(if (value.lastOrNull()?.isHighSurrogate() == true) value.dropLast(1) else value)
        }
        fun <T> keep(filter: Filter<T>) { val value = filter.state; restore += { filter.state = value } }
        fun field(key: String, name: String, type: SourceSettingType, default: JsonElement,
            options: List<SourceSettingOption> = emptyList(), apply: (JsonElement) -> Unit) {
            require(bindings.size < 128 && options.size <= 2001 && options.map { it.value }.distinct().size == options.size)
            bindings += Binding(SourceSetting(key, name, type, default, options), apply)
        }
        fun walk(filter: Filter<*>, path: String, prefix: String, depth: Int) {
            require(depth <= 8 && ++nodes <= 4096 && visited.add(filter)) { "Invalid source filter tree" }
            val name = label(prefix, text(filter.name))
            when (filter) {
                is Filter.Header, is Filter.Separator -> Unit
                is Filter.Group<*> -> {
                    // The SDK contract is List<V>; preserve the actual child objects and sequence.
                    fun <V> group(value: Filter.Group<V>) {
                        val children = value.state.toList()
                        require(children.size <= 2000)
                        restore += { value.state = children }
                        shapeChecks += { require(value.state.size == children.size && value.state.indices.all { value.state[it] === children[it] }) }
                        if (children.isNotEmpty() && (children.all { it is Filter.TriState } || children.all { it is Filter.CheckBox })) {
                            val controls = children.map { requireNotNull(it as? Filter<*>) }
                            require(controls.all { visited.add(it) } && nodes + controls.size <= 4096)
                            nodes += controls.size
                            val choices = controls.mapIndexed { index, child -> SourceSettingOption(index.toString(), text(child.name).ifBlank { "Option ${index + 1}" }) }
                            controls.forEach { keep(it) }
                            if (controls.first() is Filter.CheckBox) {
                                val checks = controls.map { it as Filter.CheckBox }
                                val defaults = checks.mapIndexedNotNull { index, child -> index.toString().takeIf { child.state } }
                                field(path, name, SourceSettingType.MULTI_ENUM, JsonArray(defaults.map(::JsonPrimitive)), choices) { selected ->
                                    val indices = selected.jsonArray.map { it.jsonPrimitive.content }.toSet()
                                    checks.forEachIndexed { index, child -> child.state = index.toString() in indices }
                                }
                            } else {
                                val states = controls.map { it as Filter.TriState }
                                require(states.all { it.state in Filter.TriState.STATE_IGNORE..Filter.TriState.STATE_EXCLUDE })
                                val included = states.mapIndexedNotNull { index, child -> index.toString().takeIf { child.isIncluded() } }
                                val excluded = states.mapIndexedNotNull { index, child -> index.toString().takeIf { child.isExcluded() } }
                                field("$path.in", "$name · include", SourceSettingType.MULTI_ENUM, JsonArray(included.map(::JsonPrimitive)), choices) { selected ->
                                    val indices = selected.jsonArray.map { it.jsonPrimitive.content }.toSet()
                                    states.forEachIndexed { index, child ->
                                        if (index.toString() in indices) child.state = Filter.TriState.STATE_INCLUDE
                                        else if (child.isIncluded()) child.state = Filter.TriState.STATE_IGNORE
                                    }
                                }
                                field("$path.out", "$name · exclude", SourceSettingType.MULTI_ENUM, JsonArray(excluded.map(::JsonPrimitive)), choices) { selected ->
                                    val indices = selected.jsonArray.map { it.jsonPrimitive.content }.toSet()
                                    states.forEachIndexed { index, child ->
                                        if (index.toString() in indices) child.state = Filter.TriState.STATE_EXCLUDE
                                        else if (child.isExcluded()) child.state = Filter.TriState.STATE_IGNORE
                                    }
                                }
                                exclusions += "$path.in" to "$path.out"
                            }
                        } else children.forEachIndexed { index, child ->
                            if (child is Filter<*>) walk(child, "$path.$index", name, depth + 1) else skipped++
                        }
                    }
                    group(filter)
                }
                is Filter.Text -> {
                    require(filter.state.length <= 512 && Charsets.UTF_8.newEncoder().canEncode(filter.state)
                        && filter.state.none { it < ' ' || it == '\u007f' })
                    keep(filter)
                    field(path, name, SourceSettingType.TEXT, JsonPrimitive(filter.state)) { filter.state = it.jsonPrimitive.content }
                }
                is Filter.CheckBox -> {
                    keep(filter)
                    field(path, name, SourceSettingType.BOOL, JsonPrimitive(filter.state)) { filter.state = it.jsonPrimitive.boolean }
                }
                is Filter.TriState -> {
                    require(filter.state in Filter.TriState.STATE_IGNORE..Filter.TriState.STATE_EXCLUDE)
                    keep(filter)
                    field(path, name, SourceSettingType.ENUM, JsonPrimitive(filter.state.toString()), listOf(
                        SourceSettingOption(Filter.TriState.STATE_IGNORE.toString(), "Ignore"),
                        SourceSettingOption(Filter.TriState.STATE_INCLUDE.toString(), "Include"),
                        SourceSettingOption(Filter.TriState.STATE_EXCLUDE.toString(), "Exclude"))) { filter.state = it.jsonPrimitive.content.toInt() }
                }
                is Filter.Select<*> -> {
                    require(filter.values.size in 1..2000 && filter.state in -1..filter.values.lastIndex)
                    val labels = filter.values.map { text(it.toString()) }
                    keep(filter)
                    shapeChecks += { require(filter.values.map { it.toString() } == labels) { "Source filter options changed" } }
                    val choices = (if (filter.state == -1) listOf(SourceSettingOption("-1", "Source decides")) else emptyList()) +
                        labels.mapIndexed { index, value -> SourceSettingOption(index.toString(), value.ifBlank { "Option ${index + 1}" }) }
                    field(path, name, SourceSettingType.ENUM, JsonPrimitive(filter.state.toString()), choices) { filter.state = it.jsonPrimitive.content.toInt() }
                }
                is Filter.Sort -> {
                    require(filter.values.size in 1..1000 && (filter.state == null || filter.state!!.index in filter.values.indices))
                    val labels = filter.values.map(::text)
                    keep(filter)
                    shapeChecks += { require(filter.values.toList() == labels) { "Source sort options changed" } }
                    val choices = listOf(SourceSettingOption("", "Source decides")) + labels.flatMapIndexed { index, value -> listOf(
                        SourceSettingOption("$index:asc", "$value · ascending"), SourceSettingOption("$index:desc", "$value · descending")) }
                    val default = filter.state?.let { "${it.index}:${if (it.ascending) "asc" else "desc"}" }.orEmpty()
                    field(path, name, SourceSettingType.ENUM, JsonPrimitive(default), choices) { value ->
                        val chosen = value.jsonPrimitive.content
                        filter.state = if (chosen.isEmpty()) null else chosen.split(':').let { Filter.Sort.Selection(it[0].toInt(), it[1] == "asc") }
                    }
                }
            }
        }
        require(original.size <= 512)
        original.forEachIndexed { index, filter -> walk(filter, "f$index", "", 0) }
        require(bindings.sumOf { it.field.options.size } <= 5000 && bindings.sumOf { binding ->
            binding.field.options.sumOf { (it.label + it.value).toByteArray(Charsets.UTF_8).size.toLong() }
        } <= 512 * 1024)
        schema = SourceSettingsSchema(bindings.map { it.field }, skipped)
    }

    fun validate(values: JsonObject) {
        require(extensionCanonical(values).size <= 64 * 1024 && values.keys.all { name -> bindings.any { it.field.key == name } })
        bindings.forEach { binding -> values[binding.field.key]?.let { value ->
            if (binding.field.type == SourceSettingType.MULTI_ENUM) {
                val items = value.extensionArray(2000)
                require(items.distinct().size == items.size && items.all { item -> item is JsonPrimitive && item.isString
                    && binding.field.options.any { it.value == item.content } })
                return@let
            }
            val primitive = value as? JsonPrimitive ?: error("Invalid source filter value")
            when (binding.field.type) {
                SourceSettingType.BOOL -> require(!primitive.isString && primitive.booleanOrNull != null)
                SourceSettingType.TEXT -> require(primitive.isString && primitive.content.length <= 512 && Charsets.UTF_8.newEncoder().canEncode(primitive.content)
                    && primitive.content.none { it < ' ' || it == '\u007f' })
                SourceSettingType.ENUM -> require(primitive.isString && binding.field.options.any { it.value == primitive.content })
                else -> error("Unsupported source filter type")
            }
        } }
        exclusions.forEach { (included, excluded) ->
            fun indices(key: String) = (values[key] ?: bindings.single { it.field.key == key }.field.default).jsonArray.map { it.jsonPrimitive.content }.toSet()
            require(indices(included).intersect(indices(excluded)).isEmpty()) { "A filter cannot be included and excluded" }
        }
    }

    /** Called only by the original serialized Mihon execution, never by UI rendering. */
    suspend fun <T> withValues(values: JsonObject, action: suspend (FilterList) -> T): T {
        validate(values); shapeChecks.forEach { it() }
        try {
            bindings.forEach { it.apply(values[it.field.key] ?: it.field.default) }
            return action(original)
        } finally { restore.forEach { it() } }
    }
    override fun toString() = "OwnedMihonFilterModel"
}

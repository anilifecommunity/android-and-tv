package com.anilili.data.storage

import com.anilili.data.extensions.extensionSha256
import com.anilili.data.library.listKey
import com.anilili.data.model.legacyAndroidAnimeRef
import java.time.LocalDate
import kotlinx.serialization.json.*

private val animeFields = setOf("animeId", "ref")
private val cardFields = setOf("title", "poster", "format", "averageScore", "position")
private val legacyRoleFields = mapOf(
    "saved" to animeFields + cardFields,
    "watched" to animeFields + cardFields + "episodes",
    "history" to animeFields + setOf("title", "poster", "episodeTitle", "provider", "category", "fromRemote", "position", "updatedAt"),
    "unit" to animeFields + setOf("unitId", "watched", "unwatched", "resumeKey"),
    "member" to animeFields + (cardFields - "position") + "parentId",
    "list-alias" to setOf("parentId", "name", "position"),
    "remote-status" to animeFields + setOf("status", "position"),
    "remote-score" to animeFields + setOf("score", "position"),
    "dismissal" to animeFields + setOf("progressAtDismissal", "position"),
    "pending" to animeFields + "position",
    "list-create" to setOf("name", "position"),
    "list-delete" to setOf("name", "position"),
    "list-add" to animeFields + setOf("name", "position"),
    "list-remove" to animeFields + setOf("name", "position"),
    "activity" to setOf("day", "count"),
    "tracker-owner" to setOf("identity"),
    "progress-event" to animeFields + setOf("eventId", "unitId", "progress", "totalEpisodes", "createdAt"),
    "progress-delivery" to setOf("eventId", "service", "identity", "attempts", "state"),
    "tracker-intent" to animeFields + setOf("intentId", "service", "identity", "operation", "value", "createdAt", "attempts", "state"),
).mapValues { (_, fields) -> fields + "role" }

internal val LEGACY_LOCAL_FIELDS = legacyRoleFields.values.flatten().toSet() + "origin"

/** Local annotations contain no clocks; unit_progress remains their single authority. */
internal fun legacyLocalRow(role: String, animeId: Int? = null, parentId: String? = null,
    fields: JsonObjectBuilder.() -> Unit): LocalEntity = LocalEntity(LocalCollection.ANIME_LOCAL, buildJsonObject {
    put("role", role)
    animeId?.let { put("animeId", it); put("ref", storageJson.encodeToJsonElement(legacyAndroidAnimeRef(it))) }
    parentId?.let { put("parentId", it) }
    fields()
})

internal fun legacyLocalKey(value: JsonObject): String {
    val role = value.getValue("role").jsonPrimitive.let { require(it.isString); it.content }
    require(value.keys == legacyRoleFields[role] || role == "progress-event" &&
        value.keys == legacyRoleFields.getValue(role) + "origin") { "Invalid local anime fields" }
    value["parentId"]?.jsonPrimitive?.let { require(it.isString); validateLocalId(it.content) }
    val id = value["animeId"]?.jsonPrimitive?.let {
        require(!it.isString)
        requireNotNull(it.intOrNull).also { number ->
            require(storageJson.decodeFromJsonElement<com.anilili.data.model.MediaRef>(value.getValue("ref")) == legacyAndroidAnimeRef(number))
        }
    }
    fun nameKey(): String {
        val name = value.getValue("name").jsonPrimitive
        require(name.isString && name.content.isNotBlank() && name.content.length <= 1024)
        return extensionSha256(listKey(name.content).toByteArray(Charsets.UTF_8))
    }
    fun nonnegative(field: String, maximum: Int = Int.MAX_VALUE, nullable: Boolean = false) {
        val number = value.getValue(field)
        if (nullable && number == JsonNull) return
        require(!number.jsonPrimitive.isString && number.jsonPrimitive.intOrNull?.let { it in 0..maximum } == true)
    }
    fun text(field: String, nullable: Boolean = false) {
        val string = value.getValue(field)
        if (nullable && string == JsonNull) return
        require(string.jsonPrimitive.isString && string.jsonPrimitive.content.length <= 2048)
    }
    for (field in listOf("position", "episodes", "progressAtDismissal", "count")) {
        if (field in value) nonnegative(field, nullable = field in setOf("episodes", "progressAtDismissal"))
    }
    if ("averageScore" in value) nonnegative("averageScore", 100, nullable = true)
    for (field in listOf("updatedAt", "score", "status")) if (field in value) require(value.getValue(field) != JsonNull)
    for (field in listOf("format", "episodeTitle")) if (field in value) text(field, nullable = true)
    for (field in listOf("provider", "category")) if (field in value) text(field)
    for (field in listOf("watched", "unwatched", "fromRemote")) value[field]?.let {
        require(!it.jsonPrimitive.isString && it.jsonPrimitive.booleanOrNull != null)
    }
    return when (role) {
        "tracker-owner" -> {
            val identity = value.getValue("identity").jsonPrimitive
            require(identity.isString && (identity.content == "guest" || TRACKER_OWNER_PATTERN.matches(identity.content)))
            role
        }
        "progress-event" -> {
            require(id != null && id > 0)
            val eventId = value.getValue("eventId").jsonPrimitive
            require(eventId.isString && PROGRESS_EVENT_PATTERN.matches(eventId.content))
            val unit = value.getValue("unitId").jsonPrimitive
            require(unit.isString && unit.content.startsWith("legacy-episode:"))
            val ordinal = unit.content.removePrefix("legacy-episode:")
            require(ordinal == legacyOrdinal(ordinal.toDouble()))
            nonnegative("progress"); require(value.getValue("progress").jsonPrimitive.int > 0)
            nonnegative("totalEpisodes", nullable = true)
            val createdAt = value.getValue("createdAt").jsonPrimitive
            require(!createdAt.isString && createdAt.longOrNull?.let { it >= 0 } == true)
            value["origin"]?.jsonPrimitive?.let { require(it.isString && it.content in LegacyProgressOrigin.entries.map { entry -> entry.name }) }
            "$role:${eventId.content}"
        }
        "progress-delivery" -> {
            val eventId = value.getValue("eventId").jsonPrimitive
            val service = value.getValue("service").jsonPrimitive
            val identity = value.getValue("identity").jsonPrimitive
            val state = value.getValue("state").jsonPrimitive
            require(eventId.isString && PROGRESS_EVENT_PATTERN.matches(eventId.content))
            require(service.isString && service.content in setOf("ANILIST", "MAL", "SIMKL"))
            require(identity.isString && TRACKER_KEY_PATTERN.matches(identity.content))
            nonnegative("attempts")
            require(state.isString && state.content in setOf("PENDING", "UNMAPPED", "RECONNECT"))
            "$role:${eventId.content}:${service.content}"
        }
        "tracker-intent" -> {
            require(id != null && id > 0)
            val intent = value.getValue("intentId").jsonPrimitive
            val service = value.getValue("service").jsonPrimitive
            val identity = value.getValue("identity").jsonPrimitive
            val operation = value.getValue("operation").jsonPrimitive
            val content = value.getValue("value").jsonPrimitive
            val state = value.getValue("state").jsonPrimitive
            val created = value.getValue("createdAt").jsonPrimitive
            require(intent.isString && PROGRESS_EVENT_PATTERN.matches(intent.content))
            require(service.isString && service.content in LegacyProgressService.entries.map { it.name })
            require(identity.isString && TRACKER_KEY_PATTERN.matches(identity.content))
            require(operation.isString && content.isString && validTrackerIntent(operation.content, content.content))
            require(state.isString && state.content in LegacyIntentState.entries.map { it.name })
            require(!created.isString && created.longOrNull?.let { it >= 0 } == true)
            nonnegative("attempts")
            "$role:${intent.content}"
        }
        "member" -> "$role:${value.getValue("parentId").jsonPrimitive.content}:$id"
        "list-alias" -> "$role:${nameKey()}"
        "list-create", "list-delete" -> "$role:${nameKey()}"
        "list-add", "list-remove" -> "$role:${nameKey()}:$id"
        "activity" -> {
            val day = value.getValue("day").jsonPrimitive
            require(!day.isString)
            val epoch = requireNotNull(day.longOrNull)
            LocalDate.ofEpochDay(epoch)
            "$role:$epoch"
        }
        "unit" -> {
            val unit = value.getValue("unitId").jsonPrimitive
            require(unit.isString && unit.content.length <= 80 && unit.content.startsWith("legacy-episode:"))
            val ordinal = unit.content.removePrefix("legacy-episode:")
            require(ordinal == legacyOrdinal(ordinal.toDouble()))
            value.getValue("resumeKey").takeUnless { it == JsonNull }?.let {
                require(it.jsonPrimitive.isString && it.jsonPrimitive.content.length <= 64 &&
                    legacyOrdinal(it.jsonPrimitive.content.toDouble()) == ordinal)
            }
            "$role:$id:${unit.content}"
        }
        else -> "$role:$id"
    }
}

private val TRACKER_OWNER_PATTERN = Regex("(ANILIST|MAL):[0-9a-f]{64}")
internal val TRACKER_KEY_PATTERN = Regex("[0-9a-f]{64}")
private val PROGRESS_EVENT_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

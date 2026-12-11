package com.anilili.data.reading

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.storage.*
import kotlinx.serialization.json.*

/** Native adaptation of the pinned predecessor ReadStore; see extensions/PREDECESSOR.json. */
internal data class ReadingPosition(val position: Int, val total: Int, val markedRead: Boolean = false) {
    fun finished(kind: MediaKind): Boolean {
        if (markedRead) return true
        if (total <= 0) return false
        val last = if (kind == MediaKind.NOVEL) total else total - 1
        return position >= last || position >= last * 0.95
    }
}

/** Exact local positions and existing portable progress commit together; no source locators are stored. */
internal class ReadingProgressStore(private val database: MediaDatabase) {
    private fun record(ref: MediaRef, unitId: String, position: ReadingPosition) =
        LocalEntity(LocalCollection.READING_POSITION, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref)); put("unitId", unitId)
            put("position", position.position); put("total", position.total); put("markedRead", position.markedRead)
        })

    private fun LocalEntity.position() = ReadingPosition(value.getValue("position").jsonPrimitive.int,
        value.getValue("total").jsonPrimitive.int, value["markedRead"]?.jsonPrimitive?.boolean ?: false)

    suspend fun get(profileId: String, ref: MediaRef, unitId: String): ReadingPosition? {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) { entity(LocalCollection.READING_POSITION, key)?.position() }
    }

    suspend fun isRead(profileId: String, ref: MediaRef, unitId: String): Boolean {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) {
            entity(LocalCollection.PROGRESS, key)?.value?.get("completed")?.jsonPrimitive?.boolean == true
        }
    }

    suspend fun save(profileId: String, ref: MediaRef, unitId: String, position: Int, total: Int, privateSession: Boolean) {
        if (privateSession) return
        val next = record(ref, unitId, ReadingPosition(position, total))
        database.transaction(profileId) {
            val previous = entity(LocalCollection.READING_POSITION, next.key)?.position()
            persist(ref, unitId, ReadingPosition(position, total, previous?.markedRead == true))
        }
    }

    /** Explicit marking is allowed in a private session; unmark also resets the saved position. */
    suspend fun setRead(profileId: String, ref: MediaRef, unitId: String, read: Boolean) {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        database.transaction(profileId) {
            val previous = entity(LocalCollection.READING_POSITION, key)?.position()
            // Reset the count too: page zero of a one-page chapter is otherwise immediately complete.
            persist(ref, unitId, if (read) (previous ?: ReadingPosition(0, 0)).copy(markedRead = true) else ReadingPosition(0, 0),
                updatePosition = !read || previous?.total?.let { it > 0 } == true)
        }
    }

    private fun MediaDatabase.Transaction.persist(ref: MediaRef, unitId: String, position: ReadingPosition, updatePosition: Boolean = true) {
        val now = System.currentTimeMillis()
        val local = record(ref, unitId, position)
        put(LocalEntity(local.collection, JsonObject(local.value + ("updatedAt" to JsonPrimitive(now)))))
        val summary = LocalEntity(LocalCollection.PROGRESS, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref)); put("unitId", unitId)
        })
        val prior = entity(LocalCollection.PROGRESS, summary.key)?.value.orEmpty().let {
            if (!position.markedRead && position.position == 0) it - setOf("textOffset", "sectionId") else it
        }
        val last = if (ref.kind == MediaKind.NOVEL) position.total else position.total - 1
        val fraction = if (last > 0) (position.position.toDouble() / last).coerceIn(0.0, 1.0) else 0.0
        put(LocalEntity(LocalCollection.PROGRESS, buildJsonObject {
            prior.forEach { (key, value) -> put(key, value) }
            summary.value.forEach { (key, value) -> put(key, value) }
            if (updatePosition) {
                if (ref.kind != MediaKind.NOVEL) put("readingPage", position.position)
                put("readingFraction", fraction)
            }
            put("completed", position.finished(ref.kind)); put("updatedAt", now)
        }))
    }
}

package com.anilili.data.reading

import com.anilili.data.model.MediaKind
import com.anilili.data.model.MediaRef
import com.anilili.data.storage.*
import kotlinx.serialization.json.*
import kotlin.math.roundToInt

/** Native adaptation of the pinned predecessor ReadStore; see extensions/PREDECESSOR.json. */
internal data class ReadingPosition(val position: Int, val total: Int, val markedRead: Boolean = false, val pageFraction: Double? = null,
    val novelImageAnchor: String? = null, val novelTextRevision: String? = null) {
    fun finished(kind: MediaKind): Boolean {
        if (markedRead) return true
        if (total <= 0) return false
        if (kind != MediaKind.NOVEL && pageFraction != null) return (position + pageFraction) / total >= 0.95
        val last = if (kind == MediaKind.NOVEL) total else total - 1
        return position >= last || position >= last * 0.95
    }
}

/** Exact local positions and existing portable progress commit together; no source locators are stored. */
internal class ReadingProgressStore(private val database: MediaDatabase) {
    suspend fun captureProgressOrigin(account: AccountScope): PhysicalProgressOrigin = database.transaction(account.profileId) {
        requireAccountScope(account); physicalProgressOrigin()
    }

    suspend fun isProgressCurrent(profileId: String, ref: MediaRef, origin: PhysicalProgressOrigin?): Boolean =
        try { database.transaction(profileId) { requirePhysicalProgress(origin, ref.target) }; true }
        catch (_: StalePhysicalProgressException) { false }
    private fun record(ref: MediaRef, unitId: String, position: ReadingPosition) =
        LocalEntity(LocalCollection.READING_POSITION, buildJsonObject {
            put("ref", storageJson.encodeToJsonElement(ref)); put("unitId", unitId)
            put("position", position.position); put("total", position.total); put("markedRead", position.markedRead)
            position.pageFraction?.let { put("pageFraction", it) }
            position.novelImageAnchor?.let { put("novelImageAnchor", it); put("novelTextRevision", requireNotNull(position.novelTextRevision)) }
        })

    private fun LocalEntity.position() = ReadingPosition(value.getValue("position").jsonPrimitive.int,
        value.getValue("total").jsonPrimitive.int, value["markedRead"]?.jsonPrimitive?.boolean ?: false,
        value["pageFraction"]?.jsonPrimitive?.doubleOrNull, value["novelImageAnchor"]?.jsonPrimitive?.content,
        value["novelTextRevision"]?.jsonPrimitive?.content)

    suspend fun get(profileId: String, ref: MediaRef, unitId: String): ReadingPosition? {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) { entity(LocalCollection.READING_POSITION, key)?.position() }
    }

    suspend fun isRead(profileId: String, ref: MediaRef, unitId: String, account: AccountScope? = null): Boolean {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) {
            if (account != null) requireAccountScope(account)
            entity(LocalCollection.PROGRESS, key)?.value?.get("completed")?.jsonPrimitive?.boolean == true
        }
    }

    suspend fun novelResume(profileId: String, ref: MediaRef, unitId: String, revision: String): Pair<Int, Int?> {
        require(ref.kind == MediaKind.NOVEL)
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) {
            val localEntity = entity(LocalCollection.READING_POSITION, key)
            val local = localEntity?.position()
            val summary = entity(LocalCollection.PROGRESS, key)?.value
            val localTime = localEntity?.value?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: 0
            val summaryTime = summary?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: 0
            val permille = local?.takeIf { it.total == 1000 && localTime >= summaryTime }?.position
                ?: ((summary?.get("readingFraction")?.jsonPrimitive?.doubleOrNull ?: 0.0) * 1000).roundToInt()
            val offset = if (summary?.get("sectionId")?.jsonPrimitive?.content == revision)
                summary?.get("textOffset")?.jsonPrimitive?.intOrNull else null
            permille.coerceIn(0, 1000) to offset
        }
    }

    suspend fun novelImageResume(profileId: String, ref: MediaRef, unitId: String, revision: String, pageIds: List<String>): String? {
        require(ref.kind == MediaKind.NOVEL && pageIds.size <= 2000 && pageIds.all(IMAGE_PAGE_ID::matches))
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) {
            val local = entity(LocalCollection.READING_POSITION, key)?.value ?: return@transaction null
            val summary = entity(LocalCollection.PROGRESS, key)?.value ?: return@transaction null
            val anchor = local["novelImageAnchor"]?.jsonPrimitive?.content
            val parsed = parseImageReadingAnchor(anchor) ?: return@transaction null
            if (local["novelTextRevision"]?.jsonPrimitive?.content != revision || summary["sectionId"]?.jsonPrimitive?.content != revision ||
                parsed.first !in pageIds || (local["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0) < (summary["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0)) null
            else anchor
        }
    }

    suspend fun imageResume(profileId: String, ref: MediaRef, unitId: String, pageIds: List<String>): Pair<Int, Double> {
        require(ref.kind in setOf(MediaKind.MANGA, MediaKind.COMIC) && pageIds.isNotEmpty() && pageIds.all(IMAGE_PAGE_ID::matches))
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        return database.transaction(profileId) {
            val localEntity = entity(LocalCollection.READING_POSITION, key)
            val local = localEntity?.position()
            val summary = entity(LocalCollection.PROGRESS, key)?.value
            val localTime = localEntity?.value?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: 0
            val summaryTime = summary?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: 0
            val anchor = parseImageReadingAnchor(summary?.get("sectionId")?.jsonPrimitive?.content)
            val anchoredIndex = anchor?.let { pageIds.indexOf(it.first) } ?: -1
            when {
                localTime > summaryTime && local != null -> local.position.coerceIn(pageIds.indices) to (local.pageFraction ?: 0.0)
                anchoredIndex >= 0 -> anchoredIndex to anchor!!.second
                anchor != null -> {
                    val progress = (summary?.get("readingFraction")?.jsonPrimitive?.doubleOrNull ?: 0.0) * pageIds.size
                    val index = progress.toInt().coerceIn(pageIds.indices)
                    index to (progress - index).coerceIn(0.0, 1.0)
                }
                else -> (summary?.get("readingPage")?.jsonPrimitive?.intOrNull ?: local?.position ?: 0).coerceIn(pageIds.indices) to
                    (local?.pageFraction ?: 0.0)
            }
        }
    }

    suspend fun save(profileId: String, ref: MediaRef, unitId: String, position: Int, total: Int, privateSession: Boolean,
        textOffset: Int? = null, textRevision: String? = null, pageFraction: Double? = null, pageId: String? = null,
        account: AccountScope? = null, novelImageAnchor: String? = null, history: SourceHistoryWrite? = null,
        origin: PhysicalProgressOrigin? = null) {
        if (privateSession || com.anilili.data.privacy.IncognitoMode.on) return
        history?.requireMatches(profileId, ref, unitId)
        require(history == null || history.account == account)
        require((textOffset == null) == (textRevision == null))
        require(textOffset == null || (ref.kind == MediaKind.NOVEL && textOffset >= 0 && Regex("text-sha256-[0-9a-f]{64}").matches(textRevision!!)))
        require((pageFraction == null) == (pageId == null))
        if (pageFraction != null) imageReadingAnchor(pageId!!, pageFraction)
        require(novelImageAnchor == null || ref.kind == MediaKind.NOVEL && textOffset != null && parseImageReadingAnchor(novelImageAnchor) != null)
        val next = record(ref, unitId, ReadingPosition(position, total, pageFraction = pageFraction,
            novelImageAnchor = novelImageAnchor, novelTextRevision = if (novelImageAnchor != null) textRevision else null))
        database.transaction(profileId) {
            if (account != null) requireAccountScope(account)
            if (com.anilili.data.privacy.IncognitoMode.on) return@transaction
            requirePhysicalProgress(origin, ref.target)
            val previous = entity(LocalCollection.READING_POSITION, next.key)?.position()
            persist(ref, unitId, next.position().copy(markedRead = previous?.markedRead == true),
                textOffset = textOffset, textRevision = textRevision, pageId = pageId)
            history?.apply(this)
        }
    }

    /** Explicit marking is allowed in a private session; unmark also resets the saved position. */
    suspend fun setRead(profileId: String, ref: MediaRef, unitId: String, read: Boolean, account: AccountScope? = null) {
        val key = record(ref, unitId, ReadingPosition(0, 0)).key
        database.transaction(profileId) {
            if (account != null) requireAccountScope(account)
            val previous = entity(LocalCollection.READING_POSITION, key)?.position()
            // Reset the count too: page zero of a one-page chapter is otherwise immediately complete.
            persist(ref, unitId, if (read) (previous ?: ReadingPosition(0, 0)).copy(markedRead = true) else ReadingPosition(0, 0),
                updatePosition = !read || previous?.total?.let { it > 0 } == true)
        }
    }

    private fun MediaDatabase.Transaction.persist(ref: MediaRef, unitId: String, position: ReadingPosition, updatePosition: Boolean = true,
        textOffset: Int? = null, textRevision: String? = null, pageId: String? = null) {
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
        val fraction = if (position.pageFraction != null && position.total > 0) (position.position + position.pageFraction) / position.total
            else if (last > 0) (position.position.toDouble() / last).coerceIn(0.0, 1.0) else 0.0
        put(LocalEntity(LocalCollection.PROGRESS, buildJsonObject {
            prior.forEach { (key, value) -> put(key, value) }
            summary.value.forEach { (key, value) -> put(key, value) }
            if (updatePosition) {
                if (ref.kind != MediaKind.NOVEL) put("readingPage", position.position)
                put("readingFraction", fraction)
            }
            put("completed", position.finished(ref.kind)); put("updatedAt", now)
            if (textOffset != null) { put("textOffset", textOffset); put("sectionId", textRevision) }
            if (pageId != null) put("sectionId", imageReadingAnchor(pageId, requireNotNull(position.pageFraction)))
        }))
    }
}

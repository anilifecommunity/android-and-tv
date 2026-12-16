package com.anilili.data.reading

import kotlinx.serialization.json.*

internal enum class ReaderTapAction(val label: String) {
    none("Nothing"), nextPage("Next page"), prevPage("Previous page"), toggleMenu("Show/hide controls"),
    scrollUp("Scroll up"), scrollDown("Scroll down"), nextChapter("Next chapter"), prevChapter("Previous chapter");

    fun mirrored() = when (this) { nextPage -> prevPage; prevPage -> nextPage; else -> this }
}

internal data class ReaderTapZone(val left: Double, val top: Double, val right: Double, val bottom: Double, val action: ReaderTapAction) {
    init { require(listOf(left, top, right, bottom).all { it.isFinite() && it in 0.0..1.0 } && left < right && top < bottom) }
    fun contains(x: Double, y: Double) = x >= left && x < right && y >= top && y < bottom
}

/** Pinned normalized rectangles, last-added precedence and paging-only RTL mirroring. */
internal class ReaderTapLayout(val zones: List<ReaderTapZone>) {
    init { require(zones.size in 1..32) }
    fun actionAt(x: Double, y: Double, rtl: Boolean = false): ReaderTapAction {
        if (!x.isFinite() || !y.isFinite() || x < 0 || x >= 1 || y < 0 || y >= 1) return ReaderTapAction.none
        val action = zones.lastOrNull { it.contains(x, y) }?.action ?: ReaderTapAction.none
        return if (rtl) action.mirrored() else action
    }
    fun withAction(index: Int, action: ReaderTapAction) = ReaderTapLayout(zones.mapIndexed { i, zone -> if (i == index) zone.copy(action = action) else zone })
    fun encode(): String = buildJsonObject { put("zones", JsonArray(zones.map { zone -> buildJsonObject {
        put("l", zone.left); put("t", zone.top); put("r", zone.right); put("b", zone.bottom); put("a", zone.action.name)
    } })) }.toString()
    override fun toString() = "ReaderTapLayout"

    companion object {
        const val MAXIMUM_JSON = 8192
        fun scrolls(mode: String) = mode in setOf("vertical", "webtoon", "vertical_paged", "scroll")
        fun default(scroll: Boolean) = ReaderTapLayout(if (scroll) listOf(
            ReaderTapZone(0.0, 0.0, 1.0, .33, ReaderTapAction.scrollUp),
            ReaderTapZone(0.0, .33, 1.0, .67, ReaderTapAction.toggleMenu),
            ReaderTapZone(0.0, .67, 1.0, 1.0, ReaderTapAction.scrollDown)) else listOf(
            ReaderTapZone(0.0, 0.0, .33, 1.0, ReaderTapAction.prevPage),
            ReaderTapZone(.33, 0.0, .67, 1.0, ReaderTapAction.toggleMenu),
            ReaderTapZone(.67, 0.0, 1.0, 1.0, ReaderTapAction.nextPage)))
        fun decode(raw: String?, scroll: Boolean): ReaderTapLayout {
            if (raw.isNullOrEmpty() || raw.length > MAXIMUM_JSON) return default(scroll)
            // The schema needs one root, one array and at most 32 zone objects; bound parser depth before decoding.
            if (raw.count { it == '{' || it == '[' } > 34 || raw.toByteArray(Charsets.UTF_8).size > MAXIMUM_JSON) return default(scroll)
            return try {
                val rows = (Json.parseToJsonElement(raw) as? JsonObject)?.get("zones") as? JsonArray ?: return default(scroll)
                if (rows.size > 32) return default(scroll)
                val zones = rows.mapNotNull { row ->
                    val zone = row as? JsonObject ?: return@mapNotNull null
                    fun number(key: String) = (zone[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
                    try { ReaderTapZone(number("l") ?: return@mapNotNull null, number("t") ?: return@mapNotNull null,
                        number("r") ?: return@mapNotNull null, number("b") ?: return@mapNotNull null,
                        ReaderTapAction.entries.firstOrNull { it.name == (zone["a"] as? JsonPrimitive)?.content } ?: ReaderTapAction.none) }
                    catch (_: IllegalArgumentException) { null }
                }
                if (zones.isEmpty()) default(scroll) else ReaderTapLayout(zones)
            } catch (_: Exception) { default(scroll) }
        }
    }
}

internal fun ReaderPreferences.tapLayout(scroll: Boolean) = ReaderTapLayout.decode(text(if (scroll) "tapZonesScroll" else "tapZonesPaged"), scroll)

/** A drag returning to its origin and a pinch ending on one finger are still not taps. */
internal class ReaderTapGesture(private val slop: Double) {
    init { require(slop.isFinite() && slop > 0) }
    private var x = 0.0
    private var y = 0.0
    private var started = 0L
    private var candidate = false
    fun begin(x: Double, y: Double, time: Long) { this.x = x; this.y = y; started = time; candidate = x.isFinite() && y.isFinite() }
    fun move(x: Double, y: Double, pointers: Int) {
        if (pointers != 1 || !x.isFinite() || !y.isFinite() || kotlin.math.hypot(x - this.x, y - this.y) > slop) candidate = false
    }
    fun end(x: Double, y: Double, time: Long): Boolean {
        move(x, y, 1)
        val tapped = candidate && time >= started && time - started <= 500
        cancel()
        return tapped
    }
    fun cancel() { candidate = false }
}

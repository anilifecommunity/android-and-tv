package com.anilili.playback

/** An MPD template stays private; the player receives only an opaque token and substitution fields. */
internal class SourceDashTemplate(private val raw: String) {
    private sealed interface Part {
        class Literal(val value: String) : Part
        class Field(val name: String, val width: Int?, val conversion: String, val expression: String) : Part
    }
    private val parts = mutableListOf<Part>()
    private val fields: List<Part.Field>
    val requiresRepresentationIds: Boolean get() = fields.any { it.name == "RepresentationID" }
    init {
        require(raw.length in 1..8192 && raw.none { it < ' ' || it == '\u007f' } && Charsets.UTF_8.newEncoder().canEncode(raw))
        val literal = StringBuilder()
        var cursor = 0
        fun flush() { if (literal.isNotEmpty()) { parts += Part.Literal(literal.toString()); literal.setLength(0) } }
        while (cursor < raw.length) {
            if (raw[cursor] != '$') { literal.append(raw[cursor++]); continue }
            if (raw.getOrNull(cursor + 1) == '$') { literal.append('$'); cursor += 2; continue }
            flush()
            val end = raw.indexOf('$', cursor + 1); require(end > cursor) { "Unterminated DASH template field" }
            val body = raw.substring(cursor + 1, end)
            val match = requireNotNull(FIELD.matchEntire(body)) { "Unsupported DASH template field" }
            val name = match.groupValues[1]
            val width = match.groupValues[3].takeIf { it.isNotEmpty() }?.toInt()?.also { require(it in 1..128 && name != "RepresentationID") }
            parts += Part.Field(name, width, match.groupValues[4].ifEmpty { "d" }, raw.substring(cursor, end + 1))
            cursor = end + 1
        }
        flush(); fields = parts.filterIsInstance<Part.Field>(); require(fields.size <= 16)
    }

    fun reference(token: String): String {
        require(token.matches(Regex("[0-9a-f]{32}")))
        // Prefix values so valid RepresentationIDs "." and ".." cannot normalize the identifier path.
        return "t/$token" + fields.joinToString("") { "/x${it.expression}" }
    }

    /** Captures come from an owned identifier URI, not an arbitrary URL or filesystem path. */
    fun render(captures: List<String>, representationIds: Set<String>): String {
        require(captures.size == fields.size && representationIds.size <= 2000)
        val values = mutableMapOf<String, String>()
        fields.zip(captures).forEach { (field, value) ->
            val normalized = if (field.name == "RepresentationID") {
                require(value.length in 1..128 && value.matches(Regex("[\\p{L}\\p{N}_.-]+")) && value in representationIds) { "Unregistered DASH representation" }
                value
            } else {
                val radix = if (field.conversion == "d") 10 else 16
                require(value.length in 1..128 && value.all { it in '0'..'9' || radix == 16 && it.lowercaseChar() in 'a'..'f' }) { "Invalid DASH numeric field" }
                val number = requireNotNull(value.toLongOrNull(radix)).also { require(it >= 0) }
                val plain = number.toString(radix).let { if (field.conversion == "X") it.uppercase(java.util.Locale.ROOT) else it }
                require(value == if (field.width == null) plain else plain.padStart(field.width, '0')) { "DASH field format changed" }
                number.toString()
            }
            val previous = values.put(field.name, normalized)
            require(previous == null || previous == normalized) { "DASH field substitutions disagree" }
        }
        var index = 0
        return buildString { parts.forEach { part ->
            when (part) { is Part.Literal -> append(part.value); is Part.Field -> append(captures[index++]) }
        } }.also { require(it.length <= 8192) }
    }
    override fun toString() = "SourceDashTemplate"
    private companion object { val FIELD = Regex("(RepresentationID|Number|Bandwidth|Time)(%0([1-9][0-9]{0,2})([dxX]?))?") }
}

package cc.anilife.runtime

/** The host applies its consent/redaction policy; SDK payloads are silent until that sink is set. */
object RuntimeLogSink {
    @Volatile var sink: ((priority: Int, tag: String, message: String) -> Unit)? = null

    internal fun emit(priority: Int, tag: String, message: String) {
        // Logging failure must not break resolution or playback.
        runCatching { sink?.invoke(priority, tag, message) }
    }
}

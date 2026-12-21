package com.anilili.data.extensions

import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig

/** Read-only parser view of the existing encrypted owner. User edits use its normal revision path. */
internal class KotatsuSourceConfig(private val owner: NativePrivateAccess, sourceName: String,
    private val verifyCurrent: () -> Unit = owner::requireCurrent) : MangaSourceConfig {
    private val preferences = owner.runtimePreferences(namespace(sourceName))

    override fun <T> get(key: ConfigKey<T>): T {
        verifyCurrent()
        val value: Any? = when (key) {
            is ConfigKey.Domain -> requireNotNull(preferences.getString(key.key, key.defaultValue)).also {
                require(it.isNotBlank()); text(it)
            }
            is ConfigKey.UserAgent -> requireNotNull(preferences.getString(key.key, key.defaultValue)).also(::text)
            is ConfigKey.PreferredImageServer -> preferences.getString(key.key, key.defaultValue)?.also(::text)
            is ConfigKey.ShowSuspiciousContent -> preferences.getBoolean(key.key, key.defaultValue)
            is ConfigKey.SplitByTranslations -> preferences.getBoolean(key.key, key.defaultValue)
            is ConfigKey.DisableUpdateChecking -> preferences.getBoolean(key.key, key.defaultValue)
            is ConfigKey.InterceptCloudflare -> preferences.getBoolean(key.key, key.defaultValue)
        }
        verifyCurrent()
        @Suppress("UNCHECKED_CAST")
        return value as T // each sealed key above fixes its exact contract type, including nullable server
    }

    private fun text(value: String) {
        require(value.length <= 4096 && Charsets.UTF_8.newEncoder().canEncode(value)
            && value.none { it < ' ' || it == '\u007f' }) { "Invalid Comics source setting" }
    }

    companion object {
        fun namespace(sourceName: String): String {
            require(sourceName.isNotBlank() && sourceName.length <= 512
                && Charsets.UTF_8.newEncoder().canEncode(sourceName) && sourceName.none { it < ' ' || it == '\u007f' })
            return "kotatsu_config_" + extensionSha256(sourceName.toByteArray(Charsets.UTF_8))
        }
    }
}

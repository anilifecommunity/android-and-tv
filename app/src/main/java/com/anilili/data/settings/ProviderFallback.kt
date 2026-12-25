package com.anilili.data.settings

internal enum class ProviderFallback(val label: String, val description: String) {
    ASSISTED("Assisted", "Choose another provider and confirm where to resume."),
    AUTOMATIC("Automatic", "Try a previously confirmed match. Ask if the edition or tracks are uncertain."),
    DISABLED("Disabled", "Retry streams only within the current provider.");

    companion object {
        fun read(value: String?) = entries.firstOrNull { it.name == value } ?: ASSISTED
    }
}

package com.lagradost.cloudstream3.plugins

internal actual fun withPluginRegistration(plugin: BasePlugin, kind: PluginRegistrationKind, action: () -> Unit) =
    com.lagradost.cloudstream3.PluginRegistrations.withCurrent(plugin, kind, action)

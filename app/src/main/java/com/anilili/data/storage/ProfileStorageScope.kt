package com.anilili.data.storage

/** LOCAL_SETTING is profile-wide; only guest/account scopes own separate chapter directories. */
internal fun profileStorageAccount(profileId: String, scope: String): AccountScope? {
    validateLocalId(profileId)
    return when (scope) {
        "local-profile" -> null
        "guest" -> AccountScope(profileId, null)
        else -> {
            val parts = scope.split(':')
            require(parts.size == 3 && parts[0] == "account") { "Unknown profile storage scope" }
            AccountScope(profileId, CloudBinding(parts[1], parts[2]))
        }
    }
}

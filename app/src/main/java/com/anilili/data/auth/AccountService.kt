package com.anilili.data.auth

/** List providers; primary-list presentation and captured completion destinations are separate. */
enum class AccountService(val label: String) {
    ANILIST("AniList"),
    MAL("MyAnimeList"),
    ;

    companion object {
        internal fun captureSession(): TrackerSession? = AuthManager.session() ?: MalAuthManager.session()

        internal fun captureSession(service: AccountService): TrackerSession? = when (service) {
            ANILIST -> AuthManager.session()
            MAL -> MalAuthManager.session()
        }

        internal fun connectedSessions(): List<TrackerSession> = entries.mapNotNull { captureSession(it) }

        /** Stable primary presentation; connecting another completion destination does not mix caches. */
        val active: AccountService?
            get() = when {
                AuthManager.isLoggedIn -> ANILIST
                MalAuthManager.isLoggedIn -> MAL
                else -> null
            }
    }
}

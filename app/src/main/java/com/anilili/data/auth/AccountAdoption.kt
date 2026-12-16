package com.anilili.data.auth

import com.anilili.data.library.LibraryStore

/**
 * Adopting a freshly obtained credential as this device's one active account.
 *
 * Shared, because a television can now receive its credential from a paired phone instead of from
 * its own WebView. The account-switch rules — which service wins, when the outgoing one is
 * dropped, and what has to happen to the local library in between — must not drift between the
 * two paths.
 */
internal object AccountAdoption {
    suspend fun adoptAniList(token: String, adoptDeviceLibrary: Boolean = true) {
        LibraryStore.changeTracker(requeueDeviceLists = adoptDeviceLibrary) {
            AuthManager.setToken(token)
            // Leave the previous service connected until its replacement has been stored.
            MalAuthManager.logout()
        }
        if (adoptDeviceLibrary) {
            LibraryStore.syncSavedToRemote()
            LibraryStore.resumePendingProgress()
        }
    }

    /** The local login's own code, exchanged with the verifier it is already holding. */
    suspend fun adoptMalCode(code: String) {
        LibraryStore.changeTracker {
            MalAuthManager.exchangeCode(code)
            AuthManager.logout()
        }
        LibraryStore.syncSavedToRemote()
        LibraryStore.resumePendingProgress()
    }

    /** A code a paired phone obtained on this device's behalf, with this device's verifier. */
    suspend fun adoptMalCode(code: String, verifier: String, adoptDeviceLibrary: Boolean = true) {
        LibraryStore.changeTracker(requeueDeviceLists = adoptDeviceLibrary) {
            MalAuthManager.exchangeCodeWithVerifier(code, verifier)
            AuthManager.logout()
        }
        if (adoptDeviceLibrary) {
            LibraryStore.syncSavedToRemote()
            LibraryStore.resumePendingProgress()
        }
    }

    suspend fun logout() {
        LibraryStore.changeTracker {
            AuthManager.logout()
            MalAuthManager.logout()
        }
    }
}

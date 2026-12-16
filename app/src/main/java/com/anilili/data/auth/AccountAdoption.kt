package com.anilili.data.auth

import com.anilili.data.library.LibraryStore

/**
 * Adopting one provider credential in the existing selected local profile.
 *
 * Shared, because a television can now receive its credential from a paired phone instead of from
 * its own WebView. Credential publication uses the native admission boundary. Other provider
 * connections and guest data stay intact; pushing existing device lists requires an explicit choice.
 */
internal object AccountAdoption {
    suspend fun adoptAniList(token: String, adoptDeviceLibrary: Boolean = false) {
        LibraryStore.changeTracker(requeueDeviceLists = adoptDeviceLibrary) {
            AuthManager.setToken(token)
        }
        if (adoptDeviceLibrary) {
            LibraryStore.syncSavedToRemote()
        }
        LibraryStore.resumePendingProgress()
    }

    /** The local login's own code, exchanged with the verifier it is already holding. */
    suspend fun adoptMalCode(code: String, adoptDeviceLibrary: Boolean = false) {
        LibraryStore.changeTracker(requeueDeviceLists = adoptDeviceLibrary) {
            MalAuthManager.exchangeCode(code)
        }
        if (adoptDeviceLibrary) LibraryStore.syncSavedToRemote()
        LibraryStore.resumePendingProgress()
    }

    /** A code a paired phone obtained on this device's behalf, with this device's verifier. */
    suspend fun adoptMalCode(code: String, verifier: String, adoptDeviceLibrary: Boolean = false) {
        LibraryStore.changeTracker(requeueDeviceLists = adoptDeviceLibrary) {
            MalAuthManager.exchangeCodeWithVerifier(code, verifier)
        }
        if (adoptDeviceLibrary) {
            LibraryStore.syncSavedToRemote()
        }
        LibraryStore.resumePendingProgress()
    }

    suspend fun logout(service: AccountService? = null) {
        LibraryStore.changeTracker(requeueDeviceLists = false) {
            if (service == null || service == AccountService.ANILIST) AuthManager.logout()
            if (service == null || service == AccountService.MAL) MalAuthManager.logout()
        }
        LibraryStore.resumePendingProgress()
    }
}

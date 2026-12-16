package com.anilili.data.extensions

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/** Holds main-process component importance while the private settings Activity is bound.
 * Preferences/code authority travel on its separately reviewed one-client capability, not here.
 */
class NativeSettingsOwnerService : Service() {
    private val lifetime = Binder()
    override fun onBind(intent: Intent?): IBinder = lifetime
}

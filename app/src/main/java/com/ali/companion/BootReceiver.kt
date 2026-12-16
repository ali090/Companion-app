package com.ali.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Brings the mascot back after the phone restarts (if it was on and autostart is enabled). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val p = Prefs(context)
        if (p.enabled && p.autostart && Settings.canDrawOverlays(context)) {
            try {
                context.startForegroundService(Intent(context, MascotService::class.java))
            } catch (e: Exception) {
                // the system refused to start it in the background; the user can open the app instead
            }
        }
    }
}

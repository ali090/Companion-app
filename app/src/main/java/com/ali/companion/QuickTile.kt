package com.ali.companion

import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: show or hide the mascot with one tap, without opening the app. */
class QuickTile : TileService() {

    override fun onStartListening() {
        refresh()
    }

    override fun onClick() {
        val prefs = Prefs(this)
        if (prefs.enabled) {
            prefs.enabled = false
            stopService(Intent(this, MascotService::class.java))
        } else if (!Settings.canDrawOverlays(this)) {
            // needs the permission first: open the settings screen
            val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivityAndCollapse(i)
            return
        } else {
            prefs.enabled = true
            startForegroundService(Intent(this, MascotService::class.java))
        }
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        t.state = if (Prefs(this).enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }
}

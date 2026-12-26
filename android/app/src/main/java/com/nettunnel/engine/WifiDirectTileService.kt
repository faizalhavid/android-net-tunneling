package com.nettunnel.engine

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nettunnel.engine.network.WifiDirectController

/**
 * Dedicated Quick Settings Tile to start/stop WiFi Direct 5 GHz group
 * directly from the Android notification shade.
 */
class WifiDirectTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (WifiDirectController.state.active) {
            WifiDirectController.stopGroup()
        } else {
            WifiDirectController.startGroup(applicationContext)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val wfd = WifiDirectController.state
        if (wfd.active) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "WFD Direct"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "${wfd.bandLabel} (${wfd.clientCount})"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "WFD Direct"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Off"
            }
        }
        tile.updateTile()
    }
}

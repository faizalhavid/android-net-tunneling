package com.nettunnel.engine

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.nettunnel.engine.settings.AppPreferences
import com.nettunnel.engine.stats.TunnelStats

class NetTunnelTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (TunnelStats.isRunning || TunnelStats.isStarting) {
            val stopIntent = Intent(this, TunnelForegroundService::class.java).apply {
                action = TunnelForegroundService.ACTION_STOP
            }
            startService(stopIntent)
        } else {
            val startIntent = Intent(this, TunnelForegroundService::class.java).apply {
                action = TunnelForegroundService.ACTION_START
                putExtra(TunnelForegroundService.EXTRA_PORT, AppPreferences.getPort(this@NetTunnelTileService))
                putExtra(TunnelForegroundService.EXTRA_NETWORK_MODE, AppPreferences.getNetworkMode(this@NetTunnelTileService).name)
            }
            ContextCompat.startForegroundService(this, startIntent)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        if (TunnelStats.isRunning || TunnelStats.isStarting) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "NetTunnel :${TunnelStats.listenPort}"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = TunnelStats.activeNetworkLabel
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "NetTunnel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Off"
            }
        }
        tile.updateTile()
    }
}

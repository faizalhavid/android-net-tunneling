package com.nettunnel.engine.settings

import android.content.Context
import com.nettunnel.engine.TunnelForegroundService
import com.nettunnel.engine.network.NetworkMode

object AppPreferences {
    private const val PREFS_NAME = "nettunnel_prefs"
    private const val KEY_PORT = "port"
    private const val KEY_NETWORK_MODE = "network_mode"
    private const val KEY_SPEED_CAP_MBPS = "speed_cap_mbps"
    private const val KEY_THERMAL_GUARD = "thermal_guard"

    fun getPort(context: Context): Int =
        prefs(context).getInt(KEY_PORT, TunnelForegroundService.DEFAULT_PORT)

    fun setPort(context: Context, port: Int) {
        prefs(context).edit().putInt(KEY_PORT, port).apply()
    }

    fun getNetworkMode(context: Context): NetworkMode =
        NetworkMode.fromName(prefs(context).getString(KEY_NETWORK_MODE, NetworkMode.AUTO.name))

    fun setNetworkMode(context: Context, mode: NetworkMode) {
        prefs(context).edit().putString(KEY_NETWORK_MODE, mode.name).apply()
    }

    fun getSpeedCapMbps(context: Context): Int =
        prefs(context).getInt(KEY_SPEED_CAP_MBPS, 0)

    fun setSpeedCapMbps(context: Context, mbps: Int) {
        prefs(context).edit().putInt(KEY_SPEED_CAP_MBPS, mbps.coerceAtLeast(0)).apply()
    }

    fun isThermalGuardEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_THERMAL_GUARD, true)

    fun setThermalGuardEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_THERMAL_GUARD, enabled).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

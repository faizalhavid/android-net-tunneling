package com.nettunnel.engine.stats

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * Lightweight sticky-intent reader for battery temperature and charging state.
 * No background polling loop — read only on UI refresh / session boundaries.
 */
object ThermalMonitor {
    const val WARN_TEMP_C = 42.0f
    const val HOT_CAP_TRIGGER_C = 43.0f
    const val HOT_CAP_RELEASE_C = 40.0f
    const val THERMAL_PACE_MBPS = 6.0

    fun readBatteryTempC(context: Context): Float {
        val intent = context.applicationContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return 0f
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        return tenths / 10.0f
    }

    fun isWarm(tempC: Float): Boolean = tempC >= WARN_TEMP_C
}

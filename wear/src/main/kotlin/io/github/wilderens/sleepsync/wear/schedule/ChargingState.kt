package io.github.wilderens.sleepsync.wear.schedule

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log

/**
 * Charging state of the watch: sleep is not tracked while it charges.
 *
 * "Charging" is decided by the fact that power is plugged in (`EXTRA_PLUGGED`), not only by
 * `BATTERY_STATUS_CHARGING`: on Wear OS power may be connected while the status still reads
 * `DISCHARGING` (slow charger, or just plugged in). That case used to let tracking start on the
 * charger.
 */
object ChargingState {

    private const val TAG = "ChargingState"

    fun isCharging(context: Context): Boolean {
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (sticky != null) {
            val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val pluggedIn = plugged != 0
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (pluggedIn || charging) {
                Log.d(TAG, "On charger: plugged=$plugged, status=$status")
                return true
            }
        }
        return context.getSystemService(BatteryManager::class.java)?.isCharging == true
    }
}

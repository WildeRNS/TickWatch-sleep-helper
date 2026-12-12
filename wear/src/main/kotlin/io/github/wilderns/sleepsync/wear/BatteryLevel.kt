package io.github.wilderns.sleepsync.wear

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * How much charge the watch has left.
 *
 * The phone shows this in its notification, and only the watch can answer it: the phone has no way to
 * ask a BLE peripheral for its battery without a battery service, which this app does not expose. The
 * sticky broadcast is read instead of polling, so asking costs nothing.
 */
object BatteryLevel {

    /** 0..100, or null when the platform refuses to answer. */
    fun percent(context: Context): Int? {
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) return (level * 100 / scale).coerceIn(0, 100)
        val capacity = runCatching {
            context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrNull() ?: -1
        return capacity.takeIf { it in 0..100 }
    }
}

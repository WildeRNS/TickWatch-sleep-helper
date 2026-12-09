package io.github.wilderens.sleepsync.wear.schedule

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log

/**
 * Стан зарядки годинника: на зарядці сон не відслідковується.
 *
 * «На зарядці» визначається за фактом підключеного живлення (`EXTRA_PLUGGED`), а не лише за
 * статусом `BATTERY_STATUS_CHARGING`: на Wear OS живлення є, а статус може лишатись
 * `DISCHARGING` (наприклад, коли зарядка повільна або щойно підключена). Саме цей випадок
 * давав старт трекінгу на зарядці.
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
                Log.d(TAG, "На зарядці: plugged=$plugged, status=$status")
                return true
            }
        }
        return context.getSystemService(BatteryManager::class.java)?.isCharging == true
    }
}

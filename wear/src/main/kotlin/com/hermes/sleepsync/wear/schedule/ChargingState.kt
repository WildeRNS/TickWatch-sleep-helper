package com.hermes.sleepsync.wear.schedule

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/** Стан зарядки годинника: на зарядці сон не відслідковується. */
object ChargingState {

    fun isCharging(context: Context): Boolean {
        val batteryManager = context.getSystemService(BatteryManager::class.java)
        if (batteryManager != null) return batteryManager.isCharging

        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }
}

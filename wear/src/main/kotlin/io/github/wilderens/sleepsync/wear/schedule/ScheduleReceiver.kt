package io.github.wilderens.sleepsync.wear.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.wilderens.sleepsync.shared.ScheduleWindow
import io.github.wilderens.sleepsync.wear.TrackingState
import io.github.wilderens.sleepsync.wear.sleep.SleepTrackingService

/**
 * Приймає будильники розкладу, події зарядки та системні події, після яких треба
 * перерахувати план (перезавантаження, зміна часу чи таймзони, оновлення застосунку).
 */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Отримано $action")

        when (action) {
            SleepScheduler.ACTION_ALARM_START -> handleStart(context)
            SleepScheduler.ACTION_ALARM_STOP -> SleepTrackingService.stopAuto(context)
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> SleepScheduler(context).applyCurrentState()

            Intent.ACTION_POWER_CONNECTED -> {
                if (TrackingState.running.value) {
                    Log.i(TAG, "Годинник поставили на зарядку — зупиняю запис")
                    SleepTrackingService.stopAuto(context)
                }
            }

            Intent.ACTION_POWER_DISCONNECTED -> SleepScheduler(context).applyCurrentState()
        }
    }

    private fun handleStart(context: Context) {
        val schedule = SleepScheduler.currentSchedule(context)
        val inWindow = schedule.enabled &&
            ScheduleWindow.isWithin(schedule, SleepScheduler.currentMinuteOfDay())

        when {
            !inWindow -> SleepScheduler(context).applyCurrentState()
            ChargingState.isCharging(context) -> {
                TrackingState.charging.value = true
                TrackingState.status.value = "Годинник на зарядці — трекінг не запущено"
                Log.i(TAG, "Пропускаю автостарт: на зарядці")
                SleepScheduler(context).applyCurrentState()
            }
            else -> SleepTrackingService.startAuto(context)
        }
    }

    private companion object {
        const val TAG = "ScheduleReceiver"
    }
}

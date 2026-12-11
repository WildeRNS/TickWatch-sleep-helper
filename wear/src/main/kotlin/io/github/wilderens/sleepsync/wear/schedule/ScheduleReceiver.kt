package io.github.wilderens.sleepsync.wear.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.wilderens.sleepsync.shared.ScheduleWindow
import io.github.wilderens.sleepsync.wear.R
import io.github.wilderens.sleepsync.wear.ha.HomeAssistantPublisher
import io.github.wilderens.sleepsync.wear.TrackingState
import io.github.wilderens.sleepsync.wear.sleep.SleepTrackingService

/**
 * Receives the schedule alarms, charger events and system events that require recomputing the
 * plan (boot, time or timezone change, app update).
 */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Received $action")

        when (action) {
            SleepScheduler.ACTION_ALARM_START -> handleStart(context)
            SleepScheduler.ACTION_ALARM_STOP -> SleepTrackingService.stopAuto(context)

            SleepTrackingService.ACTION_HEARTBEAT -> {
                // Housekeeping tick: only meaningful while a session is running.
                if (TrackingState.running.value) {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, SleepTrackingService::class.java)
                            .setAction(SleepTrackingService.ACTION_HEARTBEAT),
                    )
                }
            }

            SleepScheduler.ACTION_ALARM_SILENT_START -> {
                SilentModeController(context).apply()
                SleepScheduler(context).applyCurrentState()
            }

            SleepScheduler.ACTION_ALARM_SILENT_STOP -> {
                SilentModeController(context).restore()
                SleepScheduler(context).applyCurrentState()
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> SleepScheduler(context).applyCurrentState()

            Intent.ACTION_POWER_CONNECTED -> {
                // Just woken up and close to a charger: the best moment to deliver a pending state.
                HomeAssistantPublisher.get(context).flush()
                if (TrackingState.running.value) {
                    Log.i(TAG, "Watch put on the charger — stopping the recording")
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
                TrackingState.status.value = context.getString(R.string.status_charging_refused)
                Log.i(TAG, "Skipping auto start: the watch is charging")
                SleepScheduler(context).applyCurrentState()
            }
            else -> SleepTrackingService.startAuto(context)
        }
    }

    private companion object {
        const val TAG = "ScheduleReceiver"
    }
}

package io.github.wilderns.sleepsync.wear.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.wilderns.sleepsync.shared.ScheduleWindow
import io.github.wilderns.sleepsync.shared.SleepSchedule
import io.github.wilderns.sleepsync.wear.R
import io.github.wilderns.sleepsync.wear.TrackingState
import io.github.wilderns.sleepsync.wear.dnd.PhoneRingerMirror
import io.github.wilderns.sleepsync.wear.dnd.DndController
import java.util.Calendar

/**
 * Schedules the automatic start and stop of tracking, and the separate silent-mode window.
 *
 * The start goes through an alarm rather than straight from the receiver: Android 12+ forbids
 * starting a foreground service from the background, while an exact alarm firing grants the
 * exemption.
 *
 * If exact alarms are not available (the user did not allow them), an inexact
 * `setAndAllowWhileIdle` is used — it may be delayed, but it will fire.
 */
class SleepScheduler(private val context: Context) {

    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val store = SleepScheduleStore(context)

    /** Recompute all alarms for the current schedule, time and charging state. */
    fun applyCurrentState() {
        val schedule = store.load()
        TrackingState.schedule.value = schedule
        cancelAlarm(ACTION_ALARM_START, RC_START)
        cancelAlarm(ACTION_ALARM_STOP, RC_STOP)
        cancelAlarm(ACTION_ALARM_SILENT_START, RC_SILENT_START)
        cancelAlarm(ACTION_ALARM_SILENT_STOP, RC_SILENT_STOP)

        applyTrackingWindow(schedule)
        applySilentWindow(schedule)
    }

    /**
     * True when the schedule, clock, charger and StopState all allow an automatic start right now.
     * Used both by the alarm receiver and by the process-restart path in SleepTrackingService so a
     * manual stop or the wake-up cooldown survives a sticky restart.
     */
    fun canAutoStart(schedule: SleepSchedule = store.load()): Boolean {
        if (!schedule.enabled) return false
        val nowMinute = currentMinuteOfDay()
        if (!ScheduleWindow.isWithin(schedule, nowMinute)) return false
        if (ChargingState.isCharging(context)) return false
        val stopState = StopState(context)
        val now = System.currentTimeMillis()
        val sinceStartMs = ScheduleWindow.minutesSinceWindowStart(schedule, nowMinute) * MINUTE_MS
        val stoppedThisWindow = stopState.manualStopAtMs()?.let { it >= now - sinceStartMs } == true
        if (stoppedThisWindow) return false
        return stopState.cooldownUntilMs() == null
    }

    private fun applyTrackingWindow(schedule: SleepSchedule) {
        val dnd = DndController(context)
        if (!schedule.enabled) {
            if (dnd.isApplied()) dnd.restore()
            TrackingState.dndActive.value = false
            TrackingState.nextRunMs.value = null
            Log.i(TAG, "Auto tracking is off")
            return
        }

        val nowMinute = currentMinuteOfDay()
        if (ScheduleWindow.isWithin(schedule, nowMinute)) {
            val toEnd = ScheduleWindow.minutesUntilWindowEnd(schedule, nowMinute)
            if (toEnd > 0) scheduleAlarm(ACTION_ALARM_STOP, RC_STOP, toEnd)
            TrackingState.nextRunMs.value = null
            val charging = ChargingState.isCharging(context)
            TrackingState.charging.value = charging
            if (charging) {
                TrackingState.status.value = context.getString(R.string.status_charging_refused)
                Log.i(TAG, "Window is open, but the watch is charging")
            } else if (!TrackingState.running.value) {
                val stopState = StopState(context)
                val stoppedAt = stopState.manualStopAtMs()
                val sinceStartMs = ScheduleWindow.minutesSinceWindowStart(schedule, nowMinute) * MINUTE_MS
                val stoppedThisWindow = stoppedAt != null && stoppedAt >= System.currentTimeMillis() - sinceStartMs
                val cooldownUntil = stopState.cooldownUntilMs()
                if (stoppedThisWindow) {
                    // The user stopped it on purpose: do not resurrect the session until the window ends.
                    Log.i(TAG, "Auto start suppressed: stopped manually in this window")
                    TrackingState.status.value =
                        context.getString(R.string.status_manual_stop, schedule.startLabel)
                } else if (cooldownUntil != null) {
                    // A detected wake-up ended the last session: look again later instead of starting now.
                    val waitMinutes = ((cooldownUntil - System.currentTimeMillis()) / MINUTE_MS)
                        .toInt().coerceAtLeast(1)
                    scheduleAlarm(ACTION_ALARM_START, RC_START, waitMinutes)
                    Log.i(TAG, "Auto start in $waitMinutes min after a wake-up")
                    TrackingState.status.value = context.getString(R.string.status_recheck_in, waitMinutes)
                } else {
                    // Starting "now" through an alarm is what grants the foreground-service exemption.
                    scheduleAlarm(ACTION_ALARM_START, RC_START, 0)
                }
            }
        } else {
            // A manual stop only covers the window it happened in.
            StopState(context).clear()
            // DND belongs to detected sleep, not to the schedule: outside the window nothing sleeps.
            if (dnd.isApplied()) dnd.restore()
            TrackingState.dndActive.value = false
            val toStart = ScheduleWindow.minutesUntilWindowStart(schedule, nowMinute)
            scheduleAlarm(ACTION_ALARM_START, RC_START, toStart)
            TrackingState.nextRunMs.value = System.currentTimeMillis() + toStart * MINUTE_MS
            TrackingState.status.value =
                context.getString(R.string.status_next_start, schedule.startLabel)
            Log.i(TAG, "Next start in $toStart min")
        }
    }

    private fun applySilentWindow(schedule: SleepSchedule) {
        val silent = SilentModeController(context)
        if (!schedule.silentModeEnabled) {
            if (silent.isApplied()) silent.restore()
            PhoneRingerMirror(context).reapply()
            TrackingState.silentModeActive.value = false
            Log.i(TAG, "Silent mode schedule is off")
            return
        }
        val nowMinute = currentMinuteOfDay()
        if (ScheduleWindow.isWithinSilent(schedule, nowMinute)) {
            val toEnd = ScheduleWindow.minutesUntilSilentEnd(schedule, nowMinute)
            if (toEnd > 0) scheduleAlarm(ACTION_ALARM_SILENT_STOP, RC_SILENT_STOP, toEnd)
            val active = silent.apply() || silent.isApplied()
            TrackingState.silentModeActive.value = active
            Log.i(TAG, "Silent mode window is open (${schedule.silentStartLabel}-${schedule.silentEndLabel}), active=$active, " +
                "ends in $toEnd min")
        } else {
            if (silent.isApplied()) {
                silent.restore()
                PhoneRingerMirror(context).reapply()
            }
            TrackingState.silentModeActive.value = false
            val toStart = ScheduleWindow.minutesUntilSilentStart(schedule, nowMinute)
            scheduleAlarm(ACTION_ALARM_SILENT_START, RC_SILENT_START, toStart)
            Log.i(TAG, "Next silent mode start in $toStart min")
        }
    }

    private fun scheduleAlarm(action: String, requestCode: Int, delayMinutes: Int) {
        val manager = alarmManager ?: return
        val triggerAt = System.currentTimeMillis() + delayMinutes.coerceAtLeast(0) * MINUTE_MS + START_GRACE_MS
        val pending = pendingIntent(action, requestCode)
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        runCatching {
            if (exactAllowed) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }.onFailure { Log.e(TAG, "Failed to schedule alarm $action", it) }
    }

    private fun cancelAlarm(action: String, requestCode: Int) {
        alarmManager?.cancel(pendingIntent(action, requestCode))
    }

    private fun pendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, ScheduleReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val ACTION_ALARM_START = "io.github.wilderns.sleepsync.wear.ALARM_START"
        const val ACTION_ALARM_STOP = "io.github.wilderns.sleepsync.wear.ALARM_STOP"
        const val ACTION_ALARM_SILENT_START = "io.github.wilderns.sleepsync.wear.ALARM_SILENT_START"
        const val ACTION_ALARM_SILENT_STOP = "io.github.wilderns.sleepsync.wear.ALARM_SILENT_STOP"

        private const val RC_START = 1001
        private const val RC_STOP = 1002
        private const val RC_SILENT_START = 1003
        private const val RC_SILENT_STOP = 1004
        private const val MINUTE_MS = 60_000L

        /** Minimal delay so an alarm scheduled "now" cannot fire before the receiver is registered. */
        private const val START_GRACE_MS = 2_000L
        private const val TAG = "SleepScheduler"

        fun currentMinuteOfDay(): Int {
            val calendar = Calendar.getInstance()
            return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        }

        fun currentSchedule(context: Context): SleepSchedule = SleepScheduleStore(context).load()
    }
}

package io.github.wilderens.sleepsync.wear.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.wilderens.sleepsync.shared.ScheduleWindow
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.wear.TrackingState
import io.github.wilderens.sleepsync.wear.dnd.DndController
import java.util.Calendar

/**
 * Планування автостарту й автозупинки трекінгу.
 *
 * Старт робиться саме через будильник, а не одразу з ресивера: на Android 12+ запуск
 * foreground-сервісу з фону заборонений, а спрацювання точного будильника дає виняток.
 *
 * Якщо точні будильники недоступні (користувач не дав дозвіл), використовується
 * неточний `setAndAllowWhileIdle` — спрацює з похибкою, але спрацює.
 */
class SleepScheduler(private val context: Context) {

    private val alarmManager = context.getSystemService(AlarmManager::class.java)
    private val store = SleepScheduleStore(context)

    /** Перерахувати обидва будильники під поточний розклад, час і стан зарядки. */
    fun applyCurrentState() {
        val schedule = store.load()
        TrackingState.schedule.value = schedule
        cancelAlarm(RC_START)
        cancelAlarm(RC_STOP)

        val dnd = DndController(context)
        if (!schedule.enabled) {
            if (dnd.isApplied()) dnd.restore()
            TrackingState.nextRunMs.value = null
            Log.i(TAG, "Автотрекінг вимкнено")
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
                TrackingState.status.value = "Годинник на зарядці — трекінг не запущено"
                Log.i(TAG, "Вікно активне, але годинник на зарядці")
            } else if (!TrackingState.running.value) {
                // Старт через будильник "зараз" — це дає право підняти foreground-сервіс.
                scheduleAlarm(ACTION_ALARM_START, RC_START, 0)
            }
        } else {
            if (dnd.isApplied()) dnd.restore()
            val toStart = ScheduleWindow.minutesUntilWindowStart(schedule, nowMinute)
            scheduleAlarm(ACTION_ALARM_START, RC_START, toStart)
            TrackingState.nextRunMs.value = System.currentTimeMillis() + toStart * MINUTE_MS
            TrackingState.status.value = "Наступний старт о ${schedule.startLabel}"
            Log.i(TAG, "Наступний старт через $toStart хв")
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
        }.onFailure { Log.e(TAG, "Не вдалося поставити будильник $action", it) }
    }

    private fun cancelAlarm(requestCode: Int) {
        val action = if (requestCode == RC_START) ACTION_ALARM_START else ACTION_ALARM_STOP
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
        const val ACTION_ALARM_START = "io.github.wilderens.sleepsync.wear.ALARM_START"
        const val ACTION_ALARM_STOP = "io.github.wilderens.sleepsync.wear.ALARM_STOP"

        private const val RC_START = 1001
        private const val RC_STOP = 1002
        private const val MINUTE_MS = 60_000L
        /** Мінімальна затримка, щоб будильник "зараз" не спрацював до реєстрації ресивера. */
        private const val START_GRACE_MS = 2_000L
        private const val TAG = "SleepScheduler"

        fun currentMinuteOfDay(): Int {
            val calendar = Calendar.getInstance()
            return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        }

        fun currentSchedule(context: Context): SleepSchedule = SleepScheduleStore(context).load()
    }
}

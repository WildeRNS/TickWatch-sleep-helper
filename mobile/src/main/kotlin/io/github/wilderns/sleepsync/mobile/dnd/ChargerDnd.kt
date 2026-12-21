package io.github.wilderns.sleepsync.mobile.dnd

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.wilderns.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderns.sleepsync.shared.ScheduleWindow
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import io.github.wilderns.sleepsync.shared.formatMinuteOfDay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar

/**
 * Phone-only "Do not disturb while the watch is charging" schedule.
 *
 * The watch does nothing of its own while it sits on the charger: tracking never runs there, so the
 * nightly DND (which needs detected sleep) cannot cover such a night. The phone learns the charging
 * flag from the watch's state messages and puts *this phone* into DND inside its own window.
 *
 * Settings live only on the phone — they are not part of the shared schedule and never travel over
 * the bridge: the watch has nothing to do with this mode.
 */
object ChargerDnd {

    private const val TAG = "ChargerDnd"
    private const val PREFS = "charger_dnd"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_START = "start_minute"
    private const val KEY_END = "end_minute"
    /** Phone DND is held by the charger schedule right now; persisted so a restart still restores it. */
    private const val KEY_APPLIED = "applied"
    /** Quiet state the watch last reported (quiet sync on): the base the phone's DND is merged with. */
    private const val KEY_MIRROR_KNOWN = "mirror_known"
    private const val KEY_MIRROR_DND = "mirror_dnd"
    private const val KEY_MIRROR_RINGER = "mirror_ringer"

    const val ACTION_ALARM_START = "io.github.wilderns.sleepsync.mobile.CHARGER_DND_START"
    const val ACTION_ALARM_STOP = "io.github.wilderns.sleepsync.mobile.CHARGER_DND_STOP"
    private const val RC_START = 4001
    private const val RC_STOP = 4002
    private const val MINUTE_MS = 60_000L

    /** Minimal delay so an alarm scheduled "now" cannot fire before the receiver is registered. */
    private const val START_GRACE_MS = 2_000L

    /** Phone-local setting: the switch and the two window edges (22:30–07:30 by default). */
    data class Settings(
        val enabled: Boolean = false,
        val startMinuteOfDay: Int = 22 * 60 + 30,
        val endMinuteOfDay: Int = 7 * 60 + 30,
    ) {
        val startLabel: String get() = formatMinuteOfDay(startMinuteOfDay)
        val endLabel: String get() = formatMinuteOfDay(endMinuteOfDay)
    }

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    /** Reads the stored settings into [settings]; call once per process before showing the switch. */
    fun load(context: Context) {
        _settings.value = readSettings(context)
    }

    /** Local edit from the UI: stored, applied right away and re-armed for the next window edge. */
    fun update(context: Context, value: Settings) {
        val appContext = context.applicationContext
        prefs(appContext).edit()
            .putBoolean(KEY_ENABLED, value.enabled)
            .putInt(KEY_START, value.startMinuteOfDay)
            .putInt(KEY_END, value.endMinuteOfDay)
            .apply()
        _settings.value = value
        sync(appContext, "settings changed")
        rearm(appContext)
    }

    /** The pure part, unit-tested: does the schedule ask for DND at this minute? */
    internal fun wanted(settings: Settings, charging: Boolean, minuteOfDay: Int): Boolean =
        settings.enabled && charging &&
            ScheduleWindow.isWithin(settings.startMinuteOfDay, settings.endMinuteOfDay, minuteOfDay)

    /** Whether the charger schedule asks for DND right now, from the state the phone already has. */
    fun wantedNow(context: Context): Boolean {
        val appContext = context.applicationContext
        return wanted(
            settings = readSettings(appContext),
            charging = LiveStateRepository.get(appContext).state.value?.charging == true,
            minuteOfDay = minuteOfDay(),
        )
    }

    /** Whether the phone's DND is being held by the charger schedule (and must not be mirrored). */
    fun holdsDnd(context: Context): Boolean = prefs(context).getBoolean(KEY_APPLIED, false)

    /** Whether the last quiet report from the watch asked for DND (a DND mirrored from the watch). */
    fun mirroredDnd(context: Context): Boolean = readMirror(context)?.dnd == true

    /**
     * Applies the quiet state the watch just reported (quiet sync on).
     *
     * The phone's DND is the watch's DND *or* the charger schedule, whichever asks: a watch on the
     * charger reports DND off, and that "off" must not undo the charger window.
     */
    fun onWatchQuiet(context: Context, mirror: QuietSnapshot): Boolean {
        val appContext = context.applicationContext
        val state = mirror.normalized()
        storeMirror(appContext, state)
        val chargerWanted = wantedNow(appContext)
        if (chargerWanted && !state.dnd) markApplied(appContext, true)
        val target = QuietSnapshot(dnd = state.dnd || chargerWanted, ringerMode = state.ringerMode)
        return QuietControl.apply(appContext, target)
    }

    /**
     * Brings the phone's DND in line with the charger schedule.
     *
     * With quiet sync on, the watch's last reported DND/ringer is the base (the phone's DND is "what
     * the watch said, or the charger window"). With sync off the phone only flips DND when the
     * charger schedule itself turns it on, and leaves a DND the user set by hand alone.
     */
    fun sync(context: Context, reason: String) {
        val appContext = context.applicationContext
        val current = QuietControl.read(appContext) ?: return
        val settings = readSettings(appContext)
        val wanted = wanted(settings, LiveStateRepository.get(appContext).state.value?.charging == true, minuteOfDay())
        val mirror = if (QuietSync.enabled.value) readMirror(appContext) else null
        val held = holdsDnd(appContext)
        when {
            // Also holds when `held` is already true but the filter went away (the system can drop an
            // implicit DND on its own, e.g. on a ringer-mode change): the window still wants it on.
            wanted && !current.dnd -> {
                QuietControl.apply(
                    appContext,
                    QuietSnapshot(dnd = true, ringerMode = mirror?.ringerMode ?: current.ringerMode),
                )
                markApplied(appContext, true)
                Log.i(TAG, "Phone DND on: watch charging inside ${settings.startLabel}-${settings.endLabel} ($reason)")
            }
            // Otherwise, while something already holds DND (the watch mirror or the user), the
            // charger adds nothing.
            !wanted && held -> {
                QuietControl.apply(
                    appContext,
                    QuietSnapshot(dnd = mirror?.dnd == true, ringerMode = mirror?.ringerMode ?: current.ringerMode),
                )
                markApplied(appContext, false)
                Log.i(TAG, "Phone DND restored: the charger window no longer asks ($reason)")
            }
            else -> Unit
        }
    }

    /**
     * Arms the one alarm the schedule needs while the watch is charging: the next window edge.
     * Nothing is armed while the watch is not charging — plugging it in arrives as a state message.
     */
    fun rearm(context: Context) {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(AlarmManager::class.java) ?: return
        cancelAlarm(appContext, manager, ACTION_ALARM_START, RC_START)
        cancelAlarm(appContext, manager, ACTION_ALARM_STOP, RC_STOP)
        val settings = readSettings(appContext)
        val charging = LiveStateRepository.get(appContext).state.value?.charging == true
        if (!settings.enabled || !charging) return
        val now = minuteOfDay()
        val within = ScheduleWindow.isWithin(settings.startMinuteOfDay, settings.endMinuteOfDay, now)
        if (within) {
            val toEnd = ScheduleWindow.minutesUntil(now, settings.endMinuteOfDay)
            if (toEnd > 0) scheduleAlarm(appContext, manager, ACTION_ALARM_STOP, RC_STOP, toEnd)
        } else {
            val toStart = ScheduleWindow.minutesUntil(now, settings.startMinuteOfDay)
            scheduleAlarm(appContext, manager, ACTION_ALARM_START, RC_START, toStart)
        }
    }

    private fun scheduleAlarm(
        context: Context,
        manager: AlarmManager,
        action: String,
        requestCode: Int,
        delayMinutes: Int,
    ) {
        val triggerAt = System.currentTimeMillis() + delayMinutes.coerceAtLeast(0) * MINUTE_MS + START_GRACE_MS
        val pending = pendingIntent(context, action, requestCode)
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
        runCatching {
            if (exactAllowed) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
            Log.i(TAG, "Armed $action in $delayMinutes min")
        }.onFailure { Log.e(TAG, "Failed to schedule alarm $action", it) }
    }

    private fun cancelAlarm(context: Context, manager: AlarmManager, action: String, requestCode: Int) {
        manager.cancel(pendingIntent(context, action, requestCode))
    }

    private fun pendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, ChargerDndReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun readSettings(context: Context): Settings {
        val prefs = prefs(context)
        val defaults = Settings()
        return Settings(
            enabled = prefs.getBoolean(KEY_ENABLED, defaults.enabled),
            startMinuteOfDay = prefs.getInt(KEY_START, defaults.startMinuteOfDay),
            endMinuteOfDay = prefs.getInt(KEY_END, defaults.endMinuteOfDay),
        )
    }

    private fun markApplied(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_APPLIED, value).apply()
    }

    private fun storeMirror(context: Context, mirror: QuietSnapshot) {
        prefs(context).edit()
            .putBoolean(KEY_MIRROR_KNOWN, true)
            .putBoolean(KEY_MIRROR_DND, mirror.dnd)
            .putInt(KEY_MIRROR_RINGER, mirror.ringerMode)
            .apply()
    }

    private fun readMirror(context: Context): QuietSnapshot? {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_MIRROR_KNOWN, false)) return null
        return QuietSnapshot(
            dnd = prefs.getBoolean(KEY_MIRROR_DND, false),
            ringerMode = prefs.getInt(KEY_MIRROR_RINGER, -1),
        ).normalized()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun minuteOfDay(): Int {
        val calendar = Calendar.getInstance()
        return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }
}

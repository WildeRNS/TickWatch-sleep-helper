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
import io.github.wilderns.sleepsync.shared.ble.QuietReport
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
    /**
     * The phone's DND was turned on by the bridge (watch mirror or charger window), not by the
     * wearer or the phone's own 23:00-07:00 schedule; only such a DND may be cleared by the bridge.
     */
    private const val KEY_BRIDGE_DND = "bridge_dnd"
    /** Schema of the ownership bookkeeping; 2 means the bridge never re-applies the wearer's DND. */
    private const val KEY_OWNERSHIP_SCHEMA = "ownership_schema"
    private const val OWNERSHIP_SCHEMA = 2
    /** Charger DND stays off after a finished night until this instant (the window's end). */
    private const val KEY_AWAKE_UNTIL_UTC = "awake_until_utc"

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
            .putLong(KEY_AWAKE_UNTIL_UTC, 0L)
            .apply()
        _settings.value = value
        sync(appContext, "settings changed")
        rearm(appContext)
    }

    /** The pure part, unit-tested: does the schedule ask for DND at this minute? */
    internal fun wanted(
        settings: Settings,
        charging: Boolean,
        minuteOfDay: Int,
        awakeUntilUtcMs: Long = 0L,
        nowUtcMs: Long = Long.MAX_VALUE,
    ): Boolean =
        settings.enabled && charging &&
            nowUtcMs >= awakeUntilUtcMs &&
            ScheduleWindow.isWithin(settings.startMinuteOfDay, settings.endMinuteOfDay, minuteOfDay)

    /** Whether the charger schedule asks for DND right now, from the state the phone already has. */
    fun wantedNow(context: Context): Boolean {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        return wanted(
            settings = readSettings(appContext),
            charging = LiveStateRepository.get(appContext).state.value?.charging == true,
            minuteOfDay = minuteOfDay(),
            awakeUntilUtcMs = prefs(appContext).getLong(KEY_AWAKE_UNTIL_UTC, 0L),
            nowUtcMs = now,
        )
    }

    /**
     * The night ended with a confirmed sleep: clear the charger DND (if it holds the phone) and keep
     * it off until the current window closes, so putting the watch on its charger after getting up
     * cannot put the phone back into DND. The next window starts fresh at its next start edge.
     */
    @Synchronized
    fun onNightEnded(context: Context, endedAtUtcMs: Long) {
        val appContext = context.applicationContext
        val settings = readSettings(appContext)
        val endedMinute = minuteOfDay(endedAtUtcMs)
        if (!ScheduleWindow.isWithin(settings.startMinuteOfDay, settings.endMinuteOfDay, endedMinute)) return
        val now = System.currentTimeMillis()
        val awakeUntil = windowEndAfter(endedAtUtcMs, settings.endMinuteOfDay)
        if (awakeUntil <= now) return
        prefs(appContext).edit().putLong(KEY_AWAKE_UNTIL_UTC, awakeUntil).apply()
        val current = QuietControl.read(appContext)
        val held = holdsDnd(appContext)
        val bridge = bridgeOwnsDnd(appContext)
        if (held || bridge) {
            markApplied(appContext, false)
            markBridgeOwned(appContext, false)
            if (current?.dnd == true) {
                val ringer = QuietReport.phoneRingerForWatch(
                    phoneRinger = current.ringerMode,
                    watchRinger = readMirror(appContext)?.ringerMode ?: current.ringerMode,
                )
                QuietControl.apply(
                    appContext,
                    QuietSnapshot(dnd = false, ringerMode = ringer),
                    coerceSilent = current.ringerMode != QuietSnapshot.RINGER_SILENT,
                )
            }
            Log.i(TAG, "Phone DND cleared: the night ended and the wearer is up (off until $awakeUntil)")
        } else {
            Log.i(TAG, "Charger DND held off after the night until $awakeUntil")
        }
        rearm(appContext)
    }

    /** Local end-of-window instant at or after [endedAtUtcMs], rounded to the next minute edge. */
    internal fun windowEndAfter(endedAtUtcMs: Long, endMinuteOfDay: Int): Long {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = endedAtUtcMs
            set(Calendar.HOUR_OF_DAY, endMinuteOfDay / 60)
            set(Calendar.MINUTE, endMinuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (calendar.timeInMillis <= endedAtUtcMs) calendar.add(Calendar.DAY_OF_MONTH, 1)
        return calendar.timeInMillis
    }

    /** Whether the phone's DND is being held by the charger schedule (and must not be mirrored). */
    fun holdsDnd(context: Context): Boolean = prefs(context).getBoolean(KEY_APPLIED, false)

    /** Whether the phone's DND belongs to the bridge (watch mirror or charger), not to the phone. */
    fun bridgeOwnsDnd(context: Context): Boolean = prefs(context).getBoolean(KEY_BRIDGE_DND, false)

    fun markBridgeOwned(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_BRIDGE_DND, value).apply()
    }

    /**
     * One-time repair for the ownership latch of the builds before schema 2.
     *
     * Those builds called [QuietControl.apply] *before* storing ownership and re-applied the
     * wearer's own DND with the watch's ringer on every `watch off`. On 23 Dec that left the phone
     * in DND with `bridge_dnd=false`: the app took its own implicit rule for the wearer's DND,
     * re-applied DND together with `ringer=VIBRATE`, Android answered with
     * `set_zen_mode: off, ringerModeExternal`, the watch saw the ringer flip and sent `off` again —
     * a loop several times a second. Clearing only happens when our own implicit Zen rule exists
     * and the stored mirror says the watch asked for no DND, so an unrelated manual DND is left
     * alone.
     */
    @Synchronized
    fun clearLegacyDndLatch(context: Context) {
        val appContext = context.applicationContext
        val prefs = prefs(appContext)
        if (prefs.getInt(KEY_OWNERSHIP_SCHEMA, 1) >= OWNERSHIP_SCHEMA) return
        val currentDnd = QuietControl.read(appContext)?.dnd == true
        if (currentDnd && !bridgeOwnsDnd(appContext) && !holdsDnd(appContext) &&
            readMirror(appContext)?.dnd != true && hasOwnImplicitRule(appContext)
        ) {
            Log.i(TAG, "Clearing the DND left behind by the pre-schema-2 ownership latch")
            QuietControl.apply(
                appContext,
                QuietSnapshot(dnd = false, ringerMode = QuietSnapshot.RINGER_VIBRATE),
            )
            markBridgeOwned(appContext, false)
        }
        prefs.edit().putInt(KEY_OWNERSHIP_SCHEMA, OWNERSHIP_SCHEMA).apply()
    }

    /** Whether Android still holds the implicit Zen rule this package creates when it sets DND. */
    private fun hasOwnImplicitRule(context: Context): Boolean {
        val manager = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
        val id = "implicit_${context.packageName}"
        return runCatching {
            manager.getAutomaticZenRule(id) != null || manager.automaticZenRules.containsKey(id)
        }.getOrDefault(false)
    }

    /** Whether the last quiet report from the watch asked for DND (a DND mirrored from the watch). */
    fun mirroredDnd(context: Context): Boolean = readMirror(context)?.dnd == true

    /**
     * Applies the quiet state the watch just reported (quiet sync on).
     *
     * The phone's DND is the watch's sleep DND, the charger schedule, or a DND the phone holds by
     * itself (manual or the phone's own "Під час сну" schedule). The watch's "off" only clears a
     * DND the bridge asked for: a phone DND that is neither bridge-owned nor charger-held is the
     * wearer's own and survives the night, so the watch cannot silently end the phone's schedule.
     */
    @Synchronized
    fun onWatchQuiet(context: Context, mirror: QuietSnapshot): Boolean {
        val appContext = context.applicationContext
        val state = mirror.normalized()
        storeMirror(appContext, state)
        val chargerWanted = wantedNow(appContext)
        if (chargerWanted && !state.dnd) markApplied(appContext, true)
        val current = QuietControl.read(appContext)
        val beforeDnd = current?.dnd == true
        val bridgeOwned = bridgeOwnsDnd(appContext)
        val chargerHolds = holdsDnd(appContext)
        val ownDnd = QuietReport.phoneOwnDnd(beforeDnd, bridgeOwned, chargerHolds)
        if (ownDnd) {
            // The phone DND is neither bridge-owned nor charger-held: it belongs to the wearer or
            // to the phone's own schedule. Leave both DND *and the ringer* untouched. Re-applying
            // DND with the watch's ringer made Android drop DND via ringerModeExternal, the watch
            // reported the change back, and both sides toggled several times a second on 23 Dec.
            markBridgeOwned(appContext, false)
            Log.i(
                TAG,
                "Phone DND kept: the wearer's own DND (not mirrored), watch reported ${state.dnd} " +
                    "(no re-apply, ringer untouched)",
            )
            return false
        }
        val targetDnd = QuietReport.phoneTargetDnd(state.dnd, chargerWanted, ownDnd)
        val hadOwnership = bridgeOwned || chargerHolds
        // Ownership is stored before applying: the quiet-state broadcast this apply triggers must
        // not see the old ownership and report the DND as the wearer's own.
        markBridgeOwned(appContext, QuietReport.phoneBridgeOwnsDnd(state.dnd, chargerWanted, ownDnd))
        val targetRinger = QuietReport.phoneRingerForWatch(
            phoneRinger = current?.ringerMode ?: state.ringerMode,
            watchRinger = state.ringerMode,
        )
        val changed = QuietControl.apply(
            appContext,
            QuietSnapshot(dnd = targetDnd, ringerMode = targetRinger),
            coerceSilent = current?.ringerMode != QuietSnapshot.RINGER_SILENT,
        )
        val dndAfter = QuietControl.read(appContext)?.dnd == true
        val ownsAfter = QuietReport.phoneBridgeOwnsDndAfter(
            watchDnd = state.dnd,
            chargerWanted = chargerWanted,
            ownDnd = ownDnd,
            hadOwnership = hadOwnership,
            dndAfter = dndAfter,
        )
        markBridgeOwned(appContext, ownsAfter)
        Log.i(
            TAG,
            "Watch quiet merged: watch=${state.dnd} charger=$chargerWanted own=$ownDnd " +
                "target=$targetDnd ringer=${current?.ringerMode}->$targetRinger " +
                "bridgeOwned=$ownsAfter dndAfter=$dndAfter changed=$changed",
        )
        return changed
    }

    /**
     * Brings the phone's DND in line with the charger schedule.
     *
     * With quiet sync on, the watch's last reported DND/ringer is the base (the phone's DND is "what
     * the watch said, or the charger window"). With sync off the phone only flips DND when the
     * charger schedule itself turns it on, and leaves a DND the user set by hand alone.
     */
    @Synchronized
    fun sync(context: Context, reason: String) {
        val appContext = context.applicationContext
        val current = QuietControl.read(appContext) ?: return
        val settings = readSettings(appContext)
        val now = System.currentTimeMillis()
        val wanted = wanted(
            settings,
            LiveStateRepository.get(appContext).state.value?.charging == true,
            minuteOfDay(),
            awakeUntilUtcMs = prefs(appContext).getLong(KEY_AWAKE_UNTIL_UTC, 0L),
            nowUtcMs = now,
        )
        val mirror = if (QuietSync.enabled.value) readMirror(appContext) else null
        val held = holdsDnd(appContext)
        when {
            // Also holds when `held` is already true but the filter went away (the system can drop an
            // implicit DND on its own, e.g. on a ringer-mode change): the window still wants it on.
            wanted && !current.dnd -> {
                // Ownership first: a broadcast from the apply below must already know this DND is ours.
                markApplied(appContext, true)
                markBridgeOwned(appContext, true)
                val ringer = QuietReport.phoneRingerForWatch(
                    phoneRinger = current.ringerMode,
                    watchRinger = mirror?.ringerMode ?: current.ringerMode,
                )
                QuietControl.apply(
                    appContext,
                    QuietSnapshot(dnd = true, ringerMode = ringer),
                    coerceSilent = current.ringerMode != QuietSnapshot.RINGER_SILENT,
                )
                Log.i(TAG, "Phone DND on: watch charging inside ${settings.startLabel}-${settings.endLabel} ($reason)")
            }
            // Otherwise, while something already holds DND (the watch mirror or the user), the
            // charger adds nothing.
            !wanted && held -> {
                val mirrorDnd = mirror?.dnd == true
                markApplied(appContext, false)
                markBridgeOwned(appContext, mirrorDnd)
                val ringer = QuietReport.phoneRingerForWatch(
                    phoneRinger = current.ringerMode,
                    watchRinger = mirror?.ringerMode ?: current.ringerMode,
                )
                QuietControl.apply(
                    appContext,
                    QuietSnapshot(dnd = mirrorDnd, ringerMode = ringer),
                    coerceSilent = current.ringerMode != QuietSnapshot.RINGER_SILENT,
                )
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
        val nowMinute = minuteOfDay()
        val nowUtc = System.currentTimeMillis()
        val within = ScheduleWindow.isWithin(settings.startMinuteOfDay, settings.endMinuteOfDay, nowMinute)
        val suppressed = nowUtc < prefs(appContext).getLong(KEY_AWAKE_UNTIL_UTC, 0L)
        if (within && !suppressed) {
            val toEnd = ScheduleWindow.minutesUntil(nowMinute, settings.endMinuteOfDay)
            if (toEnd > 0) scheduleAlarm(appContext, manager, ACTION_ALARM_STOP, RC_STOP, toEnd)
        } else {
            val toStart = ScheduleWindow.minutesUntil(nowMinute, settings.startMinuteOfDay)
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

    private fun minuteOfDay(timestampMs: Long): Int {
        val calendar = Calendar.getInstance().apply { timeInMillis = timestampMs }
        return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }
}

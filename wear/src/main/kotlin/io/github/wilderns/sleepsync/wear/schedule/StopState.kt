package io.github.wilderns.sleepsync.wear.schedule

import android.content.Context

/**
 * Remembers a manual stop.
 *
 * Without it, stopping the session inside the scheduled window is undone at once: the schedule sees
 * an open window and an idle service, and starts tracking again. A manual stop therefore suppresses
 * auto start until that window ends.
 */
class StopState(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun manualStopAtMs(): Long? = prefs.getLong(KEY_MANUAL_STOP_AT, 0L).takeIf { it > 0L }

    fun markManualStop(atMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_MANUAL_STOP_AT, atMs).apply()
    }

    /**
     * Until when auto start stays down after the app itself ended a night.
     *
     * A wake-up finish is not a manual stop, so it must not block the whole window; but restarting
     * immediately is wrong too — the wearer may only have turned over, and a fresh session would begin
     * a second after the previous one ended. A cooldown lets the window be checked again later.
     */
    fun cooldownUntilMs(): Long? =
        prefs.getLong(KEY_COOLDOWN_UNTIL, 0L).takeIf { it > System.currentTimeMillis() }

    fun suppressAutoStartUntil(atMs: Long) {
        prefs.edit().putLong(KEY_COOLDOWN_UNTIL, atMs).apply()
    }

    fun clear() {
        val editor = prefs.edit()
        if (prefs.contains(KEY_MANUAL_STOP_AT)) editor.remove(KEY_MANUAL_STOP_AT)
        if (prefs.contains(KEY_COOLDOWN_UNTIL)) editor.remove(KEY_COOLDOWN_UNTIL)
        editor.apply()
    }

    private companion object {
        const val PREFS = "sleep_stop"
        const val KEY_MANUAL_STOP_AT = "manual_stop_at"
        const val KEY_COOLDOWN_UNTIL = "cooldown_until"
    }
}

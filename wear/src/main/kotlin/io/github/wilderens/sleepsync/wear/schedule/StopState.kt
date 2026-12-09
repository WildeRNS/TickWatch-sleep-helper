package io.github.wilderens.sleepsync.wear.schedule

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

    fun clear() {
        if (prefs.contains(KEY_MANUAL_STOP_AT)) prefs.edit().remove(KEY_MANUAL_STOP_AT).apply()
    }

    private companion object {
        const val PREFS = "sleep_stop"
        const val KEY_MANUAL_STOP_AT = "manual_stop_at"
    }
}

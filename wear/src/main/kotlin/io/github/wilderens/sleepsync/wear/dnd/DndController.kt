package io.github.wilderens.sleepsync.wear.dnd

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * Controls the system "Do not disturb" mode during sleep.
 *
 * Before enabling it stores the previous interruption filter and restores exactly that one after
 * sleep, so a DND the user turned on manually is not switched off behind their back.
 *
 * Requires the special ACCESS_NOTIFICATION_POLICY access: only the user can grant it in system
 * settings, it cannot be granted programmatically with `pm grant`.
 */
class DndController(context: Context) {

    private val appContext = context.applicationContext
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasAccess(): Boolean =
        notificationManager?.isNotificationPolicyAccessGranted == true

    fun accessSettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun isApplied(): Boolean = prefs.getBoolean(KEY_APPLIED, false)

    /** Turns "Do not disturb" on. Returns true if the mode is really active. */
    fun enable(): Boolean {
        val manager = notificationManager ?: return false
        if (!manager.isNotificationPolicyAccessGranted) {
            Log.w(TAG, "No notification policy access")
            return false
        }
        if (isApplied()) return true
        val previous = manager.currentInterruptionFilter
        prefs.edit()
            .putInt(KEY_PREVIOUS_FILTER, previous)
            .putBoolean(KEY_APPLIED, true)
            .apply()
        return runCatching {
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
            manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE
        }.getOrElse {
            Log.e(TAG, "Failed to enable DND", it)
            prefs.edit().putBoolean(KEY_APPLIED, false).apply()
            false
        }
    }

    /** Restores the filter that was active before sleep. Safe to call repeatedly. */
    fun restore() {
        if (!isApplied()) return
        val manager = notificationManager
        val previous = prefs.getInt(KEY_PREVIOUS_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
        if (manager != null && manager.isNotificationPolicyAccessGranted) {
            runCatching { manager.setInterruptionFilter(previous) }
                .onFailure { Log.e(TAG, "Failed to restore DND", it) }
        }
        prefs.edit().putBoolean(KEY_APPLIED, false).apply()
        Log.i(TAG, "DND restored to filter $previous")
    }

    private companion object {
        const val PREFS = "sleep_dnd"
        const val KEY_APPLIED = "applied"
        const val KEY_PREVIOUS_FILTER = "previous_filter"
        const val TAG = "DndController"
    }
}

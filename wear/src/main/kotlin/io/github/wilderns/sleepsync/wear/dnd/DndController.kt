package io.github.wilderns.sleepsync.wear.dnd

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import io.github.wilderns.sleepsync.shared.ble.QuietSync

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

    /**
     * Best available settings screen for granting the access, or null when the device has none.
     *
     * Wear OS has no `NOTIFICATION_POLICY_ACCESS_SETTINGS` screen at all, so asking for it blindly
     * throws `ActivityNotFoundException`. The screen is resolved before it is offered to the user,
     * and the fallbacks are notification settings and the app details page.
     */
    fun settingsIntent(): Intent? {
        val candidates = listOf(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName),
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", appContext.packageName, null),
            ),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = appContext.packageManager
                .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolved != null) {
                Log.i(TAG, "DND settings screen: ${intent.action} -> ${resolved.activityInfo.name}")
                return intent
            }
        }
        Log.w(TAG, "No settings screen for DND access on this device")
        return null
    }

    fun isApplied(): Boolean = prefs.getBoolean(KEY_APPLIED, false)

    /** Turns "Do not disturb" on. Returns true if the mode is really active. */
    fun enable(): Boolean {
        val manager = notificationManager ?: return false
        if (!manager.isNotificationPolicyAccessGranted) {
            Log.w(TAG, "No notification policy access")
            return false
        }
        if (isApplied()) return true
        // With quiet sync on, the DND state is mirrored from the other device, so it is not the
        // wearer's own setting to preserve: it can be the phone's evening DND that the mirror set
        // on the watch moments earlier. Remembering it left the watch in priority-only mode after
        // the night (07:42, restored "important_interruptions" instead of off) because the phone
        // had already left its own DND at 07:00.
        val previous = if (QuietSync.enabled.value) {
            NotificationManager.INTERRUPTION_FILTER_ALL
        } else {
            manager.currentInterruptionFilter
        }
        prefs.edit()
            .putInt(KEY_PREVIOUS_FILTER, previous)
            .putBoolean(KEY_APPLIED, true)
            .apply()
        return runCatching {
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
            // The system applies the filter asynchronously, so an immediate read-back still shows the
            // old value even when the switch worked (seen on TicWatch: zen_mode became 2 while this
            // check reported false). Trust a non-throwing call and log what is observed.
            val observed = manager.currentInterruptionFilter
            if (observed != NotificationManager.INTERRUPTION_FILTER_NONE) {
                Log.i(TAG, "Interruption filter is still $observed, system applies it asynchronously")
            }
            true
        }.getOrElse {
            Log.e(TAG, "Failed to enable DND", it)
            prefs.edit().putBoolean(KEY_APPLIED, false).apply()
            false
        }
    }

    /**
     * Re-applies DND when something else changed the filter while we are meant to hold it.
     *
     * The watch's own scheduled night mode writes the same system knob: a 23:00–07:00 rule ended at
     * 07:00 and dropped the filter back to priority, silently overriding ours while the detector was
     * still holding the night. Returns true when it had to re-assert.
     */
    fun reassertIfOverridden(): Boolean {
        val manager = notificationManager ?: return false
        if (!isApplied() || !manager.isNotificationPolicyAccessGranted) return false
        if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE) return false
        Log.w(TAG, "DND was switched off by something else while sleeping — re-applying")
        return runCatching {
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
            true
        }.getOrElse {
            Log.e(TAG, "Failed to re-apply DND", it)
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

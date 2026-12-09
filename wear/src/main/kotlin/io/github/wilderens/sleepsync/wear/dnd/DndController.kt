package io.github.wilderens.sleepsync.wear.dnd

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/**
 * Керування системним «Не турбувати» під час сну.
 *
 * Перед увімкненням зберігає попередній фільтр переривань і повертає саме його після сну,
 * щоб не вимикати DND, який людина увімкнула власноруч.
 *
 * Потрібен спеціальний доступ ACCESS_NOTIFICATION_POLICY — його видає лише користувач
 * у системних налаштуваннях, програмно (`pm grant`) він не надається.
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

    /** Вмикає «Не турбувати». Повертає true, якщо режим справді активний. */
    fun enable(): Boolean {
        val manager = notificationManager ?: return false
        if (!manager.isNotificationPolicyAccessGranted) {
            Log.w(TAG, "Немає доступу до політики сповіщень")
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
            Log.e(TAG, "Не вдалося увімкнути DND", it)
            prefs.edit().putBoolean(KEY_APPLIED, false).apply()
            false
        }
    }

    /** Повертає фільтр, який був до сну. Безпечно викликати кілька разів. */
    fun restore() {
        if (!isApplied()) return
        val manager = notificationManager
        val previous = prefs.getInt(KEY_PREVIOUS_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
        if (manager != null && manager.isNotificationPolicyAccessGranted) {
            runCatching { manager.setInterruptionFilter(previous) }
                .onFailure { Log.e(TAG, "Не вдалося відновити DND", it) }
        }
        prefs.edit().putBoolean(KEY_APPLIED, false).apply()
        Log.i(TAG, "DND відновлено до фільтра $previous")
    }

    private companion object {
        const val PREFS = "sleep_dnd"
        const val KEY_APPLIED = "applied"
        const val KEY_PREVIOUS_FILTER = "previous_filter"
        const val TAG = "DndController"
    }
}

package io.github.wilderns.sleepsync.wear.ble

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Wakes the app often enough to publish the charge while no session is running.
 *
 * A coroutine `delay` and a registered `ACTION_BATTERY_CHANGED` receiver both stop at the moment the
 * watch dozes: the CPU is simply not there to run them, so the phone's status line froze for twenty
 * minutes at a time (measured overnight). `setAndAllowWhileIdle` is the one timer Android honours in
 * Doze; the wake-up is short, and all it does is bring the GATT server up so the phone can pull a
 * fresh state.
 */
object StatusRefresh {

    private const val TAG = "QuietControl"
    private const val INTERVAL_MS = 30 * 60_000L

    /** The next wake-up is armed from inside the receiver, so an interrupted chain self-heals. */
    fun schedule(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + INTERVAL_MS
        runCatching {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context))
            Log.i(TAG, "Status refresh armed in ${INTERVAL_MS / 60_000} min")
        }.onFailure { Log.w(TAG, "Cannot arm the status refresh", it) }
    }

    fun cancel(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(pending(context)) }
    }

    private fun pending(context: Context): PendingIntent {
        val intent = Intent(context, StatusRefreshReceiver::class.java)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

}

package io.github.wilderns.sleepsync.mobile.ble

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Keeps the bridge service alive without the user opening the app.
 *
 * Starting a foreground service from a background process is refused on Android 12+ with
 * `ForegroundServiceStartNotAllowedException`: the phone process is often created in the background
 * (boot, system restart after a kill), and then the bridge simply never runs — the watch advertises to
 * nobody and a night sits in its outbox. An alarm that fires is itself a temporary allowlist, so a
 * self-rescheduling alarm is the one path that works from the background.
 *
 * Every firing is a CPU wake-up, so the interval is deliberately loose: a delay of a few minutes in
 * picking up a finished night costs nothing, while waking the phone every minute would.
 */
/** Action of the self-rescheduling keep-alive alarm. */
internal const val KEEP_ALIVE_ACTION = "io.github.wilderns.sleepsync.mobile.KEEP_ALIVE"

private const val TAG = "BridgeKeepAlive"

object BridgeKeepAlive {

    private const val INTERVAL_MS = 15 * 60_000L
    private const val RC = 2001

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(KEEP_ALIVE_ACTION)
        return PendingIntent.getBroadcast(
            context,
            RC,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Schedules the next wake-up; safe to call from anywhere, including before the service runs. */
    fun schedule(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + INTERVAL_MS
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(context))
            } else {
                // Inexact on purpose: this is a retry loop, not a deadline.
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(context))
            }
        }.onFailure { Log.w(TAG, "Cannot schedule the bridge keep-alive", it) }
    }
}

/** Restarts the bridge when the alarm fires, then schedules the next check. */
class KeepAliveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != KEEP_ALIVE_ACTION) return
        Log.i(TAG, "Keep-alive: making sure the bridge service is running")
        BleBridgeService.keepAlive(context)
        BridgeKeepAlive.schedule(context)
    }
}

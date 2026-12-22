package io.github.wilderns.sleepsync.mobile.dnd

import android.app.AlarmManager
import android.media.AudioManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.wilderns.sleepsync.mobile.ble.BleBridgeClient
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot

/**
 * Keeps a DND that the watch's quiet mirror put on the phone from outliving the connection.
 *
 * The mirrored DND is only ever cleared by the next quiet snapshot from the watch. On 19 Dec the
 * link dropped at 07:04, the watch turned its DND off at 07:12, and the phone (screen off, in
 * Doze) could not reconnect until 08:47: the message was never delivered and the phone sat in
 * DND for 1 h 45 min. This alarm re-checks after [STALE_MS]: linked means the watch is in charge
 * and nothing is touched; not linked means the phone has stopped being silent for a device it
 * cannot hear, unless the charger window or the phone's own DND still asks for it.
 */
object MirrorDndWatchdog {

    private const val TAG = "MirrorDndWatchdog"
    private const val RC = 2011
    const val ACTION_CHECK = "io.github.wilderns.sleepsync.mobile.MIRROR_DND_CHECK"
    private const val STALE_MS = 30 * 60_000L

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        RC,
        Intent(context, MirrorDndWatchdogReceiver::class.java).setAction(ACTION_CHECK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Called after a quiet snapshot that leaves DND on has been applied. */
    fun arm(context: Context) {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + STALE_MS
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(appContext))
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(appContext))
            }
        }.onFailure { Log.w(TAG, "Cannot schedule the mirrored DND check", it) }
    }

    /** Called when the watch's DND went off, so there is nothing left to release. */
    fun disarm(context: Context) {
        val appContext = context.applicationContext
        runCatching { appContext.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(appContext)) }
    }

    fun check(context: Context) {
        val appContext = context.applicationContext
        val current = QuietControl.read(appContext) ?: return
        if (!current.dnd) return
        if (BleBridgeClient.get(appContext).linked.value) {
            Log.i(TAG, "Mirrored DND kept: the bridge is linked")
            return
        }
        if (ChargerDnd.wantedNow(appContext)) {
            Log.i(TAG, "Mirrored DND kept: the charger window wants it")
            return
        }
        if (!ChargerDnd.bridgeOwnsDnd(appContext)) {
            Log.i(TAG, "Mirrored DND kept: the phone's DND is its own, not the bridge's")
            return
        }
        // The filter write alone is not enough on a phone where DND sits in the manual rule
        // (Lineage derives it from a silent ringer): the release also lifts the ringer to vibrate,
        // which is what cleared the mirrored DND after the watch's own quiet(dnd=false, ringer=1)
        // on 18 Dec. Verified on 19 Dec: setInterruptionFilter(ALL) returned without error and the
        // read-back was still dnd=true; changing the ringer is what the system honours.
        val changed = QuietControl.apply(
            appContext,
            QuietSnapshot(dnd = false, ringerMode = AudioManager.RINGER_MODE_VIBRATE),
        )
        ChargerDnd.markBridgeOwned(appContext, false)
        Log.i(
            TAG,
            "Mirrored DND released: the watch has been out of touch for ${STALE_MS / 60_000} min, " +
                "changed=$changed now=${QuietControl.read(appContext)}",
        )
    }
}

class MirrorDndWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MirrorDndWatchdog.ACTION_CHECK) return
        MirrorDndWatchdog.check(context)
    }
}

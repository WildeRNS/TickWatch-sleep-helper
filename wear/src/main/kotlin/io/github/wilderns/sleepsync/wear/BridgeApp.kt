package io.github.wilderns.sleepsync.wear

import android.app.Application
import android.app.NotificationManager
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.util.Log
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import io.github.wilderns.sleepsync.wear.sleep.SleepTrackingService

/**
 * Brings the BLE bridge up as soon as the watch process exists: the boot receiver, the schedule alarm
 * and the app all land here, and the phone may connect at any of those moments.
 *
 * The quiet state (DND + ringer) is mirrored in both directions: a change made on the watch is sent to
 * the phone, and a `Quiet` message from the phone is applied here. The message carries its origin, so
 * the resulting local broadcast is not echoed back and forth forever.
 */
class BridgeApp : Application() {

    private var quietReceiver: BroadcastReceiver? = null

    @Volatile
    private var lastSentQuiet: String? = null

    override fun onCreate() {
        super.onCreate()
        QuietSync.load(this)
        val server = BleBridgeServer.get(this)
        server.setListener(::onMessage)
        // Force a send on every new connection: the phone may have missed a change while away.
        server.onPeerConnected = {
            lastSentQuiet = null
            server.send(
                BridgeMessage.Settings(
                    syncQuiet = QuietSync.enabled.value,
                    atUtcMs = QuietSync.changedAt(),
                    origin = BridgeMessage.ORIGIN_WATCH,
                ),
            )
            sendQuiet(readQuietKey())
            resendLiveState()
        }
        server.start()
        registerQuietReceiver()
    }

    /**
     * Replays the current live state after a reconnect.
     *
     * The live state is a snapshot, so it is never queued on disk; without this replay a state
     * published while the phone was away never reached it, and the phone's live card kept showing the
     * previous night.
     */
    private fun resendLiveState() {
        val running = TrackingState.running.value
        // The cached snapshot may be older than the process: after a restart it is null, and the phone
        // would keep showing "tracking" for a session that ended long ago. The live truth wins.
        val snapshot = TrackingState.liveBridgeState.value
        val minutes = snapshot?.sinceUtcMs
            ?.takeIf { running && snapshot.asleep }
            ?.let { ((System.currentTimeMillis() - it) / 60_000L).toInt() }
            ?: 0
        BleBridgeServer.get(this).send(
            (snapshot ?: BridgeMessage.State(asleep = false, sessionRunning = running))
                .copy(
                    asleep = running && snapshot?.asleep == true,
                    sinceUtcMs = if (running) snapshot?.sinceUtcMs else null,
                    minutes = minutes,
                    sessionRunning = running,
                    atUtcMs = System.currentTimeMillis(),
                    // The charge has certainly moved since the snapshot was taken.
                    batteryPercent = BatteryLevel.percent(this),
                ),
        )
    }

    private fun onMessage(message: BridgeMessage) {
        when (message) {
            is BridgeMessage.Settings -> {
                if (message.origin == BridgeMessage.ORIGIN_WATCH) return
                val applied = QuietSync.applyRemote(this, message.syncQuiet, message.atUtcMs)
                if (!message.syncQuiet) lastSentQuiet = null
                Log.i(TAG, "Phone set quiet sync to ${message.syncQuiet} applied=$applied")
            }

            is BridgeMessage.Quiet -> {
                if (message.origin == BridgeMessage.ORIGIN_WATCH) return
                if (!QuietSync.enabled.value) {
                    Log.i(TAG, "Quiet sync is off, ignoring the phone state")
                    return
                }
                QuietControl.apply(this, QuietSnapshot(message.dnd, message.ringerMode)).let { changed ->
                    Log.i(TAG, "Applied the phone quiet state: dnd=${message.dnd} ringer=${message.ringerMode} changed=$changed")
                }
                lastSentQuiet = readQuietKey()
            }

            is BridgeMessage.WakeRequest -> {
                // The phone's notification button: the watch owns the night, so ending it happens here.
                if (!TrackingState.running.value) {
                    Log.i(TAG, "Wake requested, but no session is running")
                    return
                }
                Log.i(TAG, "Wake requested from the phone, stopping the session")
                // A running service accepts a start command from the background; this is the same
                // path as the in-app stop button, so the session is finished and delivered.
                runCatching { SleepTrackingService.stop(this) }
                    .onFailure { Log.w(TAG, "Cannot stop tracking on request", it) }
            }

            else -> Unit
        }
    }

    private fun registerQuietReceiver() {
        if (quietReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!QuietSync.enabled.value) return
                sendQuiet(readQuietKey())
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            quietReceiver = receiver
        }.onFailure { Log.w(TAG, "Cannot watch the quiet state", it) }
    }

    /** Sends the current DND/ringer state unless it is the one we just applied or sent. */
    private fun sendQuiet(key: String?) {
        if (!QuietSync.enabled.value) return
        val snapshot = QuietControl.read(this) ?: return
        if (key == null || key == lastSentQuiet) return
        lastSentQuiet = key
        BleBridgeServer.get(this).send(
            BridgeMessage.Quiet(
                dnd = snapshot.dnd,
                ringerMode = snapshot.ringerMode,
                atUtcMs = System.currentTimeMillis(),
                origin = BridgeMessage.ORIGIN_WATCH,
            ),
        )
        Log.i(TAG, "Sent the watch quiet state: $snapshot")
    }

    private fun readQuietKey(): String? {
        val snapshot = QuietControl.read(this) ?: return null
        return "${snapshot.dnd}:${snapshot.ringerMode}"
    }

    private companion object {
        const val TAG = "QuietControl"
    }
}

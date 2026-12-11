package io.github.wilderns.sleepsync.mobile.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.wilderns.sleepsync.mobile.R
import io.github.wilderns.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderns.sleepsync.mobile.data.SleepRepository
import io.github.wilderns.sleepsync.mobile.ha.HomeAssistantPublisher
import io.github.wilderns.sleepsync.shared.LiveSleepState
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import kotlinx.serialization.json.Json

/**
 * Keeps the BLE link to the watch alive and turns everything that arrives into phone-side actions.
 *
 * The watch is the only source of truth for sleep; the phone is the only device with an internet
 * connection worth using. So: `State` becomes the live card and the Home Assistant publish, `Session`
 * becomes a stored night, and `Quiet` is applied to DND/ringer. In the other direction the phone
 * reports its own DND/ringer changes, which is how the two devices stay in step.
 */
class BleBridgeService : Service() {

    private val json = Json { ignoreUnknownKeys = true }
    private var receiver: BroadcastReceiver? = null

    @Volatile
    private var lastSentQuiet: QuietSnapshot? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification())
        QuietSync.load(this)
        val client = BleBridgeClient.get(this)
        client.setListener(::handle)
        client.onPeerConnected = {
            client.send(
                BridgeMessage.Settings(
                    syncQuiet = QuietSync.enabled.value,
                    atUtcMs = QuietSync.changedAt(),
                    origin = BridgeMessage.ORIGIN_PHONE,
                ),
            )
            sendQuiet()
        }
        client.start()
        registerQuietReceiver()
        Log.i(TAG, "Bridge service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        BleBridgeClient.get(this).start()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        BleBridgeClient.get(this).setListener(null)
        super.onDestroy()
    }

    private fun handle(message: BridgeMessage) {
        when (message) {
            is BridgeMessage.State -> {
                val live = LiveSleepState(
                    sessionRunning = message.sessionRunning,
                    asleep = message.asleep,
                    sessionStartedUtcMs = null,
                    asleepSinceUtcMs = message.sinceUtcMs,
                    updatedAtUtcMs = message.atUtcMs.takeIf { it > 0 } ?: System.currentTimeMillis(),
                )
                LiveStateRepository.get(this).update(live)
                HomeAssistantPublisher.get(this).onState(live)
                Log.i(TAG, "Watch state: asleep=${message.asleep} minutes=${message.minutes}")
            }

            is BridgeMessage.Session -> {
                val session = BridgeJson.decodeSession(message.payload)
                if (session == null) {
                    Log.w(TAG, "Cannot decode a session from the watch")
                } else {
                    SleepRepository.get(this).upsert(session)
                    Log.i(TAG, "Stored the night ${session.sessionId}")
                }
            }

            is BridgeMessage.Quiet -> {
                if (message.origin == BridgeMessage.ORIGIN_WATCH) {
                    if (!QuietSync.enabled.value) {
                        Log.i(TAG, "Quiet sync is off, ignoring the watch state")
                        return
                    }
                    val target = QuietSnapshot(dnd = message.dnd, ringerMode = message.ringerMode)
                    val changed = QuietControl.apply(this, target)
                    lastSentQuiet = QuietControl.read(this)
                    Log.i(TAG, "Applied the watch quiet state: $target changed=$changed")
                }
            }

            is BridgeMessage.Settings -> {
                if (message.origin == BridgeMessage.ORIGIN_PHONE) return
                val applied = QuietSync.applyRemote(this, message.syncQuiet, message.atUtcMs)
                lastSentQuiet = null
                Log.i(TAG, "Watch set quiet sync to ${message.syncQuiet} applied=$applied")
            }

            is BridgeMessage.Ack -> Unit
        }
    }

    private fun registerQuietReceiver() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                sendQuiet()
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(broadcastReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(broadcastReceiver, filter)
            }
            receiver = broadcastReceiver
        }.onFailure { Log.w(TAG, "Cannot watch the quiet state", it) }
    }

    /** Sends the current DND/ringer state unless sync is off or it is the state we just applied. */
    private fun sendQuiet() {
        if (!QuietSync.enabled.value) return
        val snapshot = QuietControl.read(this) ?: return
        if (snapshot.sameAs(lastSentQuiet)) return
        lastSentQuiet = snapshot
        BleBridgeClient.get(this).send(
            BridgeMessage.Quiet(
                dnd = snapshot.dnd,
                ringerMode = snapshot.ringerMode,
                atUtcMs = System.currentTimeMillis(),
                origin = BridgeMessage.ORIGIN_PHONE,
            ),
        )
        Log.i(TAG, "Sent the phone quiet state: $snapshot")
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.bridge_channel), NotificationManager.IMPORTANCE_MIN),
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.bridge_title))
            .setContentText(getString(R.string.bridge_text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "BleBridge"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFICATION_ID = 0x51

        fun start(context: Context) {
            val intent = Intent(context, BleBridgeService::class.java)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "Cannot start the bridge service", it) }
        }
    }
}

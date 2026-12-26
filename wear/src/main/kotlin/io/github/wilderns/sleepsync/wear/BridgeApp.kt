package io.github.wilderns.sleepsync.wear

import android.app.Application
import android.app.NotificationManager
import android.os.BatteryManager
import android.os.Build
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.util.Log
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietReport
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot
import io.github.wilderns.sleepsync.wear.dnd.PhoneMirrorDnd
import io.github.wilderns.sleepsync.wear.dnd.PhoneRingerMirror
import io.github.wilderns.sleepsync.shared.ble.ScheduleStamp
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import io.github.wilderns.sleepsync.wear.ble.StatusRefresh
import io.github.wilderns.sleepsync.wear.schedule.ChargingState
import io.github.wilderns.sleepsync.wear.schedule.ScheduleCoordinator
import io.github.wilderns.sleepsync.wear.sleep.SleepTrackingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    private var powerReceiver: BroadcastReceiver? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var lastSentQuiet: String? = null

    /** Last charge actually pushed to the phone, so a broadcast storm does not become BLE traffic. */
    private var lastStatusPercent = -1
    private var lastStatusCharging: Boolean? = null
    private var lastStatusAtMs = 0L
    private var pendingStatusJob: Job? = null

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
            sendSchedule()
        }
        server.start()
        registerQuietReceiver()
        registerPowerReceiver()
        startStatusRefresh()
        StatusRefresh.schedule(this)
    }

    /**
     * Entry point for the Doze-exempt alarm: the process may have just been created by it.
     *
     * Bringing the server up is what matters here — the phone connects and the connect handler replays
     * the state — but sending straight away covers an already-connected link.
     */
    fun publishStatusNow() {
        Log.i(TAG, "Status refresh woke the app")
        BleBridgeServer.get(this).start()
        resendLiveState()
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
                    sessionStartedUtcMs = if (running) TrackingState.startedAtMs.value else null,
                    atUtcMs = System.currentTimeMillis(),
                    // The charge has certainly moved since the snapshot was taken.
                    batteryPercent = BatteryLevel.percent(this),
                    charging = ChargingState.isCharging(this),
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
                // The ringer follows the phone even when the DND part is gated below: a silent
                // phone must put the watch into vibrate, and a normal phone restores what it had.
                val ringerChanged = PhoneRingerMirror(this).apply(message.ringerMode)
                val allowDnd = when {
                    message.dnd -> true
                    TrackingState.dndActive.value -> {
                        // The session's own sleep DND is active: the phone's "off" (its schedule
                        // ending at 07:00 or its switch) must not turn off the sleep DND early.
                        Log.i(TAG, "Phone quiet DND off ignored: the session's sleep DND is still on")
                        false
                    }
                    !PhoneMirrorDnd.isOwned(this) -> {
                        // The watch's DND is its own (bedtime rule or the wearer) — the phone does
                        // not own it and cannot clear it just because the phone's own DND went off.
                        Log.i(TAG, "Phone quiet DND off ignored: the watch's DND is not the phone's mirror")
                        false
                    }
                    else -> true
                }
                if (allowDnd) {
                    val before = QuietControl.read(this)?.dnd == true
                    val current = QuietControl.read(this)
                    val wanted = QuietSnapshot(message.dnd, current?.ringerMode ?: message.ringerMode)
                    QuietControl.apply(this, wanted).let { changed ->
                        Log.i(
                            TAG,
                            "Applied the phone quiet state: dnd=${message.dnd} " +
                                "ringer=${wanted.ringerMode} changed=$changed " +
                                "(ringerChanged=$ringerChanged, phoneRinger=${message.ringerMode})",
                        )
                    }
                    if (message.dnd) {
                        // Only a DND the phone's "on" turned on is ours to release later.
                        if (!before) PhoneMirrorDnd.mark(this, true)
                    } else {
                        PhoneMirrorDnd.mark(this, false)
                    }
                }
                // Not lastSentQuiet = readQuietKey(): the broadcast this apply triggers must still
                // report the gated state, otherwise the phone never hears the correction (it sat in
                // DND after the watch had already applied the phone's "off" — 07:45).
                lastSentQuiet = null
            }

            is BridgeMessage.Phone -> {
                // Only an "on" report holds the DND gate open; the detector itself gets both
                // directions with the phone's own timestamp.
                if (message.screenOn) TrackingState.phoneUsedAtMs.value = System.currentTimeMillis()
                SleepTrackingService.onPhoneScreen(message.screenOn, message.atUtcMs)
                Log.i("BleBridge", "Phone screen on=${message.screenOn}")
            }

            is BridgeMessage.Schedule -> {
                if (message.origin == BridgeMessage.ORIGIN_WATCH) return
                val local = ScheduleStamp.changedAt(this)
                if (!ScheduleStamp.shouldApply(local, message.atUtcMs)) {
                    Log.i(TAG, "Ignoring an older schedule from the phone")
                    return
                }
                ScheduleStamp.mark(this, message.atUtcMs)
                ScheduleCoordinator(this).apply(message.schedule)
                TrackingState.schedule.value = message.schedule
                // Echo the applied copy back so the phone can mark its edit as synced; the equal
                // stamp is harmless (the phone will not loop it again).
                sendSchedule()
                Log.i(TAG, "Schedule applied from the phone: ${message.schedule.startLabel}-${message.schedule.endLabel}")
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

    /**
     * Tells the phone what the schedule is now.
     *
     * The stamp is the last local edit, so the other side can tell a fresh choice from a stale copy it
     * already has.
     */
    fun sendSchedule() {
        val schedule = ScheduleCoordinator(this).current()
        BleBridgeServer.get(this).send(
            BridgeMessage.Schedule(
                schedule = schedule,
                atUtcMs = ScheduleStamp.changedAt(this),
                origin = BridgeMessage.ORIGIN_WATCH,
            ),
        )
    }

    /**
     * Charge level changes while the watch sits idle on the charger, and no service is running then to
     * publish it, so plugging in or out refreshes the phone's status line immediately.
     */
    private fun registerPowerReceiver() {
        if (powerReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                    // A level step is the common case while the watch sits idle and no service is
                    // running to publish it; ignoring it left the phone showing an old percentage.
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level < 0 || scale <= 0) return
                    publishStatus(level * 100 / scale, intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
                    return
                }
                Log.i(TAG, "Power state changed: ${intent.action}")
                val percent = BatteryLevel.percent(this@BridgeApp) ?: -1
                publishStatus(percent, ChargingState.isCharging(this@BridgeApp), force = true)
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            powerReceiver = receiver
        }.onFailure { Log.w(TAG, "Cannot watch the power state", it) }
    }

    /**
     * Puts a fresh charge into the phone's status line when it actually changed.
     *
     * Battery broadcasts arrive for every level step and every plug, which would be one BLE write per
     * percent; the interval keeps the line honest without spending the radio on it, and the trailing
     * send makes sure the last value still goes out.
     */
    private fun publishStatus(percent: Int, charging: Boolean, force: Boolean = false) {
        val changed = percent != lastStatusPercent || charging != lastStatusCharging
        if (!changed && !force) return
        val now = System.currentTimeMillis()
        val wait = STATUS_MIN_INTERVAL_MS - (now - lastStatusAtMs)
        if (!force && wait > 0) {
            pendingStatusJob?.cancel()
            pendingStatusJob = scope.launch {
                delay(wait)
                lastStatusPercent = percent
                lastStatusCharging = charging
                lastStatusAtMs = System.currentTimeMillis()
                Log.i(TAG, "Status published after the throttle: $percent%, charging=$charging")
                resendLiveState()
            }
            return
        }
        lastStatusPercent = percent
        lastStatusCharging = charging
        lastStatusAtMs = now
        Log.i(TAG, "Status published on a battery change: $percent%, charging=$charging")
        resendLiveState()
    }

    /**
     * A slow refresh keeps the charge and charging flag honest while no session is running.
     *
     * It deliberately does not ask whether a peer is recorded: a link that exists but is missing from
     * the server's memory used to stop this loop, and the phone then showed a frozen percentage for
     * tens of minutes. Sending into an empty link is cheap, the snapshot waits in the outbox and the
     * flush on the next connect delivers it.
     */
    private fun startStatusRefresh() {
        scope.launch {
            while (true) {
                delay(STATUS_REFRESH_MS)
                resendLiveState()
                // A quiet report that was lost with the link used to leave the phone's mirrored DND
                // until the next reconnect; a slow re-send heals it without waiting for one.
                lastSentQuiet = null
                sendQuiet(readQuietKey())
            }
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
        val snapshot = reportedQuiet() ?: return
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

    /**
     * The quiet state as the phone may see it, which is not always the raw filter.
     *
     * The watch's own bedtime rule (22:00-07:00) and the phone's own 23:00-07:00 schedule turn DND
     * on without any sleep; reporting the raw filter let both mirror each other and stay in DND
     * after getting up (Zen log 07:25: manual rule enabler = this app, filter still 2). And while
     * awake with a still body, the old gate still reported the sleep DND as on. DND belongs to the
     * night: the watch reports only the sleep DND this session owns, on a night it confirmed
     * asleep, so a schedule, a manual DND or an awake-but-still body cannot hold the phone silent.
     */
    private fun reportedQuiet(): QuietSnapshot? {
        val actual = QuietControl.read(this) ?: return null
        // Gating DND off on a watch whose ringer is still silent for a moment after the session
        // ended would send the one state Android turns back into DND; normalize it to vibrate.
        return QuietSnapshot(
            dnd = QuietReport.dndFromWatch(
                tracking = TrackingState.running.value,
                asleep = TrackingState.asleep.value,
                ownDnd = TrackingState.dndActive.value,
            ),
            ringerMode = actual.ringerMode,
        ).normalized()
    }

    private fun readQuietKey(): String? {
        val snapshot = reportedQuiet() ?: return null
        return "${snapshot.dnd}:${snapshot.ringerMode}"
    }

    /**
     * Called when a night ends (wake detected, the phone's "I'm awake" request or the stop button):
     * the gated report may have flipped to DND off without any filter broadcast, so tell the phone.
     */
    fun publishQuietNow() {
        sendQuiet(readQuietKey())
    }

    private companion object {
        const val TAG = "QuietControl"
        const val STATUS_REFRESH_MS = 15 * 60_000L

        /** At most one status write per this interval; a status line does not need every percent step. */
        const val STATUS_MIN_INTERVAL_MS = 30_000L
    }
}

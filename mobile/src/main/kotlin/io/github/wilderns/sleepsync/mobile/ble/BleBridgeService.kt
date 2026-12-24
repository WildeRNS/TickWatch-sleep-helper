package io.github.wilderns.sleepsync.mobile.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.widget.RemoteViews
import io.github.wilderns.sleepsync.mobile.MainActivity
import io.github.wilderns.sleepsync.mobile.R
import io.github.wilderns.sleepsync.mobile.data.BridgeUiPrefs
import io.github.wilderns.sleepsync.mobile.dnd.ChargerDnd
import io.github.wilderns.sleepsync.mobile.dnd.MirrorDndWatchdog
import io.github.wilderns.sleepsync.mobile.data.SettingsRepository
import io.github.wilderns.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderns.sleepsync.mobile.data.SleepRepository
import io.github.wilderns.sleepsync.mobile.ha.HomeAssistantPublisher
import io.github.wilderns.sleepsync.shared.LiveSleepState
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietReport
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot
import io.github.wilderns.sleepsync.shared.ble.ScheduleStamp
import io.github.wilderns.sleepsync.shared.ble.QuietSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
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

    /** Set from the notification button until the watch reports the session as finished. */
    @Volatile
    private var wakeRequested = false
    private var wakeResetJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        BridgeUiPrefs.load(this)
        ChargerDnd.load(this)
        startForeground(NOTIFICATION_ID, notification(currentInput()))
        // The notification is a status line: it follows the watch state, the link, the sync switch
        // and this phone's own display preference.
        scope.launch {
            combine(
                LiveStateRepository.get(this@BleBridgeService).state,
                BleBridgeClient.get(this@BleBridgeService).linked,
                QuietSync.enabled,
                BridgeUiPrefs.rich,
            ) { live, linked, sync, rich -> NotificationInput(live, linked, sync, rich) }
                .collect { refreshNotification(it) }
        }
        QuietSync.load(this)
        // Repair a DND latch left by the pre-schema-2 ownership bookkeeping before the link can
        // report quiet states again.
        ChargerDnd.clearLegacyDndLatch(this)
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
            sendSchedule()
            sendPhoneActivity()
        }
        client.start()
        registerQuietReceiver()
        // The stored "watch is charging" flag outlived the process and a window edge may have passed
        // while nothing was armed, so the charger schedule is re-evaluated on every service start.
        ChargerDnd.sync(this, "service start")
        ChargerDnd.rearm(this)
        Log.i(TAG, "Bridge service started")
    }

    /** Tells the watch what the schedule is now, with the stamp of the last edit made here. */
    private fun sendSchedule() {
        val schedule = SettingsRepository.get(this).schedule.value
        BleBridgeClient.get(this).send(
            BridgeMessage.Schedule(
                schedule = schedule,
                atUtcMs = ScheduleStamp.changedAt(this),
                origin = BridgeMessage.ORIGIN_PHONE,
            ),
        )
        Log.i(TAG, "Sent the phone schedule: ${schedule.startLabel}-${schedule.endLabel}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WAKE) requestWake()
        if (intent?.action == ACTION_KEEP_ALIVE_START) BleBridgeClient.get(this).reconnect()
        else BleBridgeClient.get(this).start()
        return START_STICKY
    }

    /**
     * The notification's "I'm awake" button.
     *
     * The watch decides when a night ends, so the phone only asks; the button stays disabled-looking
     * until the next `State` arrives, and a failed send is retried by the notification refresh.
     */
    private fun requestWake() {
        if (!(LiveStateRepository.get(this).state.value?.sessionRunning == true)) {
            Log.i(TAG, "Wake requested, but no session is running")
            return
        }
        wakeRequested = true
        refreshNotification(currentInput())
        BleBridgeClient.get(this).send(BridgeMessage.WakeRequest(System.currentTimeMillis()))
        Log.i(TAG, "Asked the watch to finish the session")
        wakeResetJob?.cancel()
        wakeResetJob = scope.launch {
            delay(WAKE_TIMEOUT_MS)
            if (wakeRequested) {
                Log.w(TAG, "The watch did not confirm the wake request")
                wakeRequested = false
                refreshNotification(currentInput())
            }
        }
    }

    /**
     * The two notification lines are coloured for the shade's night setting when the notification
     * is built; switching the phone theme has to rebuild it, or the old colour stays on the new
     * background until the next watch state arrives.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshNotification(currentInput())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        val client = BleBridgeClient.get(this)
        client.setListener(null)
        // Do not leave a scanning/GATT client running with no listener: onFrame would no longer ack
        // (it refuses without a listener), but the radio and retry loop would still run for nobody.
        client.stop()
        super.onDestroy()
    }

    private fun handle(message: BridgeMessage) {
        when (message) {
            is BridgeMessage.State -> {
                val live = LiveSleepState(
                    sessionRunning = message.sessionRunning,
                    asleep = message.asleep,
                    sessionStartedUtcMs = message.sessionStartedUtcMs,
                    asleepSinceUtcMs = message.sinceUtcMs,
                    updatedAtUtcMs = message.atUtcMs.takeIf { it > 0 } ?: System.currentTimeMillis(),
                    batteryPercent = message.batteryPercent,
                    charging = message.charging,
                    wakeCount = message.wakeCount,
                )
                if (!message.sessionRunning && wakeRequested) {
                    // The watch confirmed: the button must not stay in its "finishing" state.
                    wakeRequested = false
                    wakeResetJob?.cancel()
                }
                LiveStateRepository.get(this).update(live)
                Log.i(TAG, "Watch state: asleep=${message.asleep} minutes=${message.minutes}")
                // Every heartbeat from the watch is answered with the current screen state: that is
                // how the watch knows whether the wearer is still awake in bed with the phone.
                sendPhoneActivity()
                // The charging flag decides the phone's own DND window: state messages are the only
                // place it changes, so both the sync and the next window edge belong here.
                ChargerDnd.sync(this, "watch state")
                ChargerDnd.rearm(this)
            }

            is BridgeMessage.Session -> {
                val session = BridgeJson.decodeSession(message.payload)
                    ?: throw IllegalStateException("Cannot decode the session from the watch")
                val stored = SleepRepository.get(this).upsert(session)
                if (!stored) throw java.io.IOException("Cannot persist session ${session.sessionId}")
                HomeAssistantPublisher.get(this).onSession(session)
                if (session.asleepStartUtcMs != null) {
                    // A night with confirmed sleep is over: the wearer is up, so the charger window
                    // must not keep (or put back) the phone in DND for the rest of the morning.
                    ChargerDnd.onNightEnded(this, session.endUtcMs)
                }
                Log.i(TAG, "Stored the night ${session.sessionId}")
            }

            is BridgeMessage.Quiet -> {
                if (message.origin == BridgeMessage.ORIGIN_WATCH) {
                    if (!QuietSync.enabled.value) {
                        Log.i(TAG, "Quiet sync is off, ignoring the watch state")
                        return
                    }
                    val target = QuietSnapshot(dnd = message.dnd, ringerMode = message.ringerMode).normalized()
                    // The charger window is merged in: the watch on the charger reports DND off, and
                    // that "off" must not undo the phone's own charger DND.
                    val changed = ChargerDnd.onWatchQuiet(this, target)
                    // A mirrored DND must not outlive the link that reported it (see the watchdog).
                    if (QuietControl.read(this)?.dnd == true) MirrorDndWatchdog.arm(this)
                    else MirrorDndWatchdog.disarm(this)
                    lastSentQuiet = QuietControl.read(this)?.normalized()
                    Log.i(TAG, "Applied the watch quiet state: $target changed=$changed")
                }
            }

            is BridgeMessage.Settings -> {
                if (message.origin == BridgeMessage.ORIGIN_PHONE) return
                val applied = QuietSync.applyRemote(this, message.syncQuiet, message.atUtcMs)
                lastSentQuiet = null
                ChargerDnd.sync(this, "quiet sync changed")
                Log.i(TAG, "Watch set quiet sync to ${message.syncQuiet} applied=$applied")
            }

            is BridgeMessage.Schedule -> {
                if (message.origin == BridgeMessage.ORIGIN_PHONE) {
                    Log.i(TAG, "Ignoring our own schedule echo")
                    return
                }
                val local = ScheduleStamp.changedAt(this)
                if (!ScheduleStamp.shouldApply(local, message.atUtcMs)) {
                    Log.i(TAG, "Ignoring an older schedule from the watch")
                    return
                }
                ScheduleStamp.mark(this, message.atUtcMs)
                SettingsRepository.get(this).onRemoteState(message.schedule)
                // The watch applied our edit; its confirmation clears the phone's "not synced" marker.
                SettingsRepository.get(this).markSynced()
                Log.i(TAG, "Schedule applied from the watch: ${message.schedule.startLabel}-${message.schedule.endLabel}")
            }

            is BridgeMessage.Ack -> Unit

            // Only the phone sends a phone state; hearing one back would be a protocol mistake.
            is BridgeMessage.Phone -> Unit

            // Only the phone sends a wake request; hearing one back would be a protocol mistake.
            is BridgeMessage.WakeRequest -> Log.w(TAG, "Ignoring a wake request on the phone side")
        }
    }

    private fun registerQuietReceiver() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            // Reading in bed is not sleep: the watch holds DND back while the screen is in use.
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_SCREEN_OFF) {
                    sendPhoneActivity()
                    return
                }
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

    private var lastSentScreenOn: Boolean? = null
    private var lastSentScreenAtMs = 0L

    /** Tells the watch whether this phone's screen is on; the watch answers with DND gating. */
    private fun sendPhoneActivity() {
        val screenOn = getSystemService(PowerManager::class.java)?.isInteractive == true
        val now = System.currentTimeMillis()
        // Three GATT callbacks announce one connection; one message says the same thing. A heartbeat
        // answer still goes out when nothing changed, because the watch ages its timestamp out.
        if (screenOn == lastSentScreenOn && now - lastSentScreenAtMs < 3_000L) return
        lastSentScreenOn = screenOn
        lastSentScreenAtMs = now
        BleBridgeClient.get(this).send(BridgeMessage.Phone(screenOn = screenOn, atUtcMs = now))
        Log.i(TAG, "Sent the phone screen state: on=$screenOn")
    }

    /** Sends the current DND/ringer state unless sync is off or it is the state we just applied. */
    private fun sendQuiet() {
        if (!QuietSync.enabled.value) return
        val raw = QuietControl.read(this) ?: return
        val snapshot = raw.normalized()
        if (snapshot != raw) {
            Log.i(TAG, "Normalized the phone quiet state $raw to $snapshot before sending")
        }
        if (snapshot.sameAs(lastSentQuiet)) return
        // Two DNDs must never travel back to the watch: the charger window (the watch does nothing in
        // that mode) and the DND this phone mirrored from the watch in the first place. Sending the
        // mirror back made the two devices hold each other in DND after the night (07:25, Zen log).
        if (!QuietReport.phoneSendsQuiet(
                dnd = snapshot.dnd,
                chargerHolds = ChargerDnd.holdsDnd(this),
                mirroredFromWatch = ChargerDnd.mirroredDnd(this),
            )
        ) {
            lastSentQuiet = snapshot
            Log.i(TAG, "Not sending the phone quiet state: this DND is the charger schedule's or mirrored from the watch")
            return
        }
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

    /** What the notification needs; a data class so the refresh reads one consistent snapshot. */
    private data class NotificationInput(
        val live: LiveSleepState?,
        val linked: Boolean,
        val sync: Boolean,
        val rich: Boolean,
    )

    private fun currentInput() = NotificationInput(
        live = LiveStateRepository.get(this).state.value,
        linked = BleBridgeClient.get(this).linked.value,
        sync = QuietSync.enabled.value,
        rich = BridgeUiPrefs.rich.value,
    )

    private fun notification(input: NotificationInput): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.bridge_channel), NotificationManager.IMPORTANCE_MIN),
            )
        }
        // The title used to be a constant "Connected to the watch", so a dead link read as a live
        // one under a text that said "No link". The title now says what the link is doing.
        val title = getString(if (input.linked) R.string.bridge_title else R.string.bridge_title_no_link)
        val status = statusText(input)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(status)
            .setStyle(Notification.DecoratedCustomViewStyle())
            // The system template wraps the three-part status row at its 14 sp; a RelativeSizeSpan on
            // the content text is ignored there (checked on Android 15), so the content area is ours
            // and the line is drawn at the smaller size from notification_status.xml.
            .setCustomContentView(
                RemoteViews(packageName, R.layout.notification_status).apply {
                    setTextViewText(R.id.notif_title, title)
                    setTextViewText(R.id.notif_status, status)
                    // The app theme is a fixed Light one, so ?android:attr/textColorPrimary in the
                    // layout resolves to near-black even when the phone (and SystemUI's shade) is in
                    // dark mode; the text then sat unreadable on the dark notification. Colour the
                    // two lines here from the system night setting instead.
                    val night = (Resources.getSystem().configuration.uiMode and
                        Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    setTextColor(R.id.notif_title, if (night) 0xFFFFFFFF.toInt() else 0xDE000000.toInt())
                    setTextColor(R.id.notif_status, if (night) 0xCCFFFFFF.toInt() else 0x8A000000.toInt())
                },
            )
            // A watch glyph says which app the ongoing notification belongs to; the one thing that
            // changes on its own is replaced only while the watch sits on the charger: a battery
            // with a bolt, which is the state the glyph itself is reporting.
            .setSmallIcon(
                if (input.linked && input.live?.charging == true) {
                    R.drawable.ic_battery_charging
                } else {
                    R.drawable.ic_watch_notification
                },
            )
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            // The line changes on every state message; a sound or a vibration per change would be noise.
            .setOnlyAlertOnce(true)
        // The button only makes sense while a night is being tracked, which is exactly when the
        // wearer may want to say they are up without reaching for the watch.
        if (input.rich && input.live?.sessionRunning == true && !wakeRequested) {
            builder.addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_wake),
                    getString(R.string.notif_action_wake),
                    wakeIntent(),
                ).build(),
            )
        }
        return builder.build()
    }

    /** One line: charge, link, and what the watch is doing. Falls back to the plain description. */
    private fun statusText(input: NotificationInput): String {
        if (!input.rich) return getString(R.string.bridge_text)
        if (wakeRequested) return getString(R.string.bridge_status_waking)
        val live = input.live
        // A battery number is only worth printing while the watch is talking to us: the stored one is
        // whatever the phone last heard, which can be a day old while looking perfectly live.
        // The watch dozes between sessions, so the number can be tens of minutes old while the link
        // itself is healthy. A reading time stays truthful however late the line is redrawn, which a
        // "minutes ago" counter would not: it only ticks when something else refreshes the notification.
        val readingAgeMinutes = live
            ?.let { ((System.currentTimeMillis() - it.updatedAtUtcMs) / 60_000L).toInt() }
            ?.coerceAtLeast(0)
            ?: 0
        val battery = when (BridgeStatus.batteryForm(input.linked, live?.batteryPercent, live?.charging == true, readingAgeMinutes)) {
            BatteryForm.NO_LINK -> getString(R.string.bridge_status_battery_no_link)
            BatteryForm.UNKNOWN -> getString(R.string.bridge_status_battery_unknown)
            BatteryForm.AGED -> getString(
                R.string.bridge_status_battery_aged,
                "${live?.batteryPercent}%",
                clockTime(live?.updatedAtUtcMs ?: System.currentTimeMillis()),
            )
            BatteryForm.CHARGING -> getString(R.string.bridge_status_battery_charging, "${live?.batteryPercent}%")
            BatteryForm.PLAIN -> getString(R.string.bridge_status_battery, "${live?.batteryPercent}%")
        }
        val link = when {
            !input.linked -> getString(R.string.bridge_status_no_link)
            input.sync -> getString(R.string.bridge_status_synced)
            else -> getString(R.string.bridge_status_link_only)
        }
        val sleep = when (
            BridgeStatus.sleepForm(
                linked = input.linked,
                sessionRunning = live?.sessionRunning == true,
                asleep = live?.asleep == true,
                wakeCount = live?.wakeCount ?: 0,
                ageMinutes = readingAgeMinutes,
            )
        ) {
            SleepForm.STALE -> getString(
                R.string.bridge_status_stale,
                clockTime(live?.updatedAtUtcMs ?: System.currentTimeMillis()),
            )
            SleepForm.ASLEEP_WOKE -> getString(R.string.bridge_status_asleep_woke, "${live?.wakeCount}")
            SleepForm.ASLEEP -> getString(R.string.bridge_status_asleep)
            SleepForm.TRACKING -> getString(R.string.bridge_status_tracking)
            SleepForm.IDLE -> getString(R.string.bridge_status_idle)
        }
        return getString(R.string.bridge_status_line, battery, link, sleep)
    }

    /** Local wall-clock time of a reading, for the "as of" suffix. */
    private fun clockTime(utcMs: Long): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(utcMs))

    private fun refreshNotification(input: NotificationInput = currentInput()) {
        val manager = getSystemService(NotificationManager::class.java)
        runCatching { manager.notify(NOTIFICATION_ID, notification(input)) }
            .onFailure { Log.w(TAG, "Cannot refresh the bridge notification", it) }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        RC_OPEN,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun wakeIntent(): PendingIntent = PendingIntent.getService(
        this,
        RC_WAKE,
        Intent(this, BleBridgeService::class.java).setAction(ACTION_WAKE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "BleBridge"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFICATION_ID = 0x51
        private const val RC_OPEN = 3000
        private const val RC_WAKE = 3001
        private const val WAKE_TIMEOUT_MS = 60_000L


        /** Notification action: finish the running night from the phone. */
        const val ACTION_WAKE = "io.github.wilderns.sleepsync.mobile.WAKE"

        /** Start action of the keep-alive alarm: a fresh scan attempt, not just "is it running". */
        const val ACTION_KEEP_ALIVE_START = "io.github.wilderns.sleepsync.mobile.KEEP_ALIVE_START"

        fun keepAlive(context: Context) {
            val intent = Intent(context, BleBridgeService::class.java).setAction(ACTION_KEEP_ALIVE_START)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "Cannot start the bridge service from the keep-alive", it) }
        }

        fun start(context: Context) {
            val intent = Intent(context, BleBridgeService::class.java)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w(TAG, "Cannot start the bridge service", it) }
        }
    }
}

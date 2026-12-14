package io.github.wilderns.sleepsync.wear.sleep

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import io.github.wilderns.sleepsync.shared.ScheduleWindow
import io.github.wilderns.sleepsync.wear.MainActivity
import io.github.wilderns.sleepsync.wear.R
import io.github.wilderns.sleepsync.wear.BatteryLevel
import io.github.wilderns.sleepsync.wear.TrackingState
import io.github.wilderns.sleepsync.wear.dnd.DndController
import io.github.wilderns.sleepsync.wear.ha.HomeAssistantPublisher
import io.github.wilderns.sleepsync.wear.schedule.ChargingState
import io.github.wilderns.sleepsync.wear.schedule.ScheduleReceiver
import io.github.wilderns.sleepsync.wear.schedule.SleepScheduleStore
import io.github.wilderns.sleepsync.wear.schedule.SleepScheduler
import io.github.wilderns.sleepsync.wear.schedule.StopState
import io.github.wilderns.sleepsync.shared.LiveSleepState
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import io.github.wilderns.sleepsync.wear.sync.LiveStateSender
import io.github.wilderns.sleepsync.wear.sync.PendingQueue
import io.github.wilderns.sleepsync.wear.sync.SleepSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Foreground service that keeps the sensor pipeline alive overnight.
 *
 * Wear OS does not deliver accelerometer/heart-rate callbacks in the background without a
 * foreground service, so the service shows an ongoing notification and holds a partial wake lock.
 *
 * The service never runs while the watch is charging: a start in that state is refused, and if the
 * charger is plugged in mid-session the session is finished and saved.
 */
class SleepTrackingService : LifecycleService() {

    private var detector: SleepDetector? = null
    private var collector: SensorCollector? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionStartedAt = 0L
    private var lastAsleep = false
    private var lastBatteryLogMs = 0L
    private var lastHeartbeatMs = 0L
    private var dndReasserts = 0
    private var lastLiveStateKey: List<Any?>? = null
    private var lastHeartWindowMs = 0L
    private var motionCount = 0
    private var pulseCount = 0
    private var powerReceiverRegistered = false
    private var lastPulseSeen = 0

    /**
     * Scope that is not tied to the service lifecycle.
     *
     * Stopping tracking must be able to save the session and send it to the phone, so
     * `stopSelf()` is only called after that work completes (see [stopTracking]).
     */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)


    /**
     * Periodic housekeeping driven by an inexact alarm so it survives Doze: advance the detector's
     * clock, keep DND in step, notice the charger, log the battery and open a PPG window now and then.
     * Five minutes is a compromise — every firing is a CPU wake-up.
     */
    private fun heartbeat() {
        if (!TrackingState.running.value) return
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatMs < MIN_HEARTBEAT_GAP_MS) return
        lastHeartbeatMs = now
        val activeDetector = detector
        activeDetector?.poll(now)
        Log.i(
            TAG,
            "Heartbeat: detector=${activeDetector != null} asleep=${activeDetector?.asleep} " +
                "epochs=${activeDetector?.epochCount()}",
        )
        applyDetectedState()
        // Staying awake inside the window ends the night; stirring inside it does not. Fifteen
        // minutes of confirmed awake time is a morning, three minutes of turning over is not.
        val awakeDetector = detector
        if (awakeDetector != null && !awakeDetector.asleep && TrackingState.running.value &&
            !insideSleepWindow()
        ) {
            val awakeMs = awakeDetector.awakeTotalMs(now)
            if (awakeMs >= SESSION_END_AWAKE_MS) {
                trace("awake for ${awakeMs / 60_000} min, finishing the night")
                StopState(this).suppressAutoStartUntil(now + REARM_MINUTES * 60_000L)
                trace("auto start in $REARM_MINUTES min (not a manual stop)")
                stopTracking(reason = getString(R.string.status_sleep_finished))
                return
            }
        }
        // Keeps the Home Assistant minute counter fresh without publishing on every heartbeat.
        if (TrackingState.running.value) publishDetectedState()
        // A state that never reached Home Assistant gets another chance while the service runs.
        HomeAssistantPublisher.get(this).flush()
        syncDndWithDetection()
        reassertDndIfOverridden()
        if (ChargingState.isCharging(this)) {
            TrackingState.charging.value = true
            Log.i(TAG, "Watch is charging — finishing the session (periodic check)")
            stopTracking(reason = getString(R.string.status_charging_stopped))
            return
        }
        logBatteryOnceInAWhile()
        // Pulse samples are the part of a night nobody can see afterwards without a line in the trace:
        // a window that collects nothing looks exactly like one that was never opened.
        val pulseTotal = activeDetector?.pulseCount() ?: 0
        if (pulseTotal != lastPulseSeen) {
            trace("pulse samples +${pulseTotal - lastPulseSeen} (total $pulseTotal)")
            lastPulseSeen = pulseTotal
        }
        if (now - lastHeartWindowMs >= HEART_WINDOW_PERIOD_MS) {
            lastHeartWindowMs = now
            trace("heart window opened (pulses so far $pulseTotal)")
            collector?.openHeartWindow()
        }
        scheduleHeartbeat()
    }

    private fun scheduleHeartbeat() {
        val manager = getSystemService(AlarmManager::class.java)
        val pending = heartbeatIntent()
        runCatching {
            manager?.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + HEARTBEAT_MS,
                pending,
            )
        }.onFailure { Log.w(TAG, "Failed to schedule the heartbeat", it) }
    }

    private fun cancelHeartbeat() {
        getSystemService(AlarmManager::class.java)?.cancel(heartbeatIntent())
    }

    private fun heartbeatIntent(): PendingIntent {
        val intent = Intent(this, ScheduleReceiver::class.java).setAction(ACTION_HEARTBEAT)
        return PendingIntent.getBroadcast(
            this,
            RC_HEARTBEAT,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** Periodic battery line: the only way to see what a night actually costs. */
    private fun logBatteryOnceInAWhile() {
        val now = System.currentTimeMillis()
        if (now - lastBatteryLogMs < BATTERY_LOG_MS) return
        lastBatteryLogMs = now
        val battery = getSystemService(BatteryManager::class.java)
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val elapsedMin = (now - sessionStartedAt) / 60_000
        Log.i(TAG, "Battery ${level}% after $elapsedMin min of tracking")
        trace("battery=$level% elapsed=${elapsedMin}min")
    }

    /**
     * Appends one line to a small file in the app's private storage.
     *
     * Logcat is a ring buffer in RAM: overnight, on a watch nobody can reach over Wi-Fi, it may be
     * recycled before anyone reads it. A file survives, and it is the only way to see afterwards how
     * the battery actually behaved.
     */
    private fun trace(message: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            File(filesDir, TRACE_FILE).appendText("$stamp $message\n")
        }.onFailure { Log.w(TAG, "Unable to append to $TRACE_FILE", it) }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    if (TrackingState.running.value) {
                        Log.i(TAG, "Watch is charging — finishing the session")
                        stopTracking(reason = getString(R.string.status_charging_stopped))
                    }
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    Log.i(TAG, "Charger disconnected — re-evaluating the schedule")
                    SleepScheduler(this@SleepTrackingService).applyCurrentState()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopTracking()
                return START_NOT_STICKY
            }
            ACTION_START -> startTracking(auto = intent.getBooleanExtra(EXTRA_AUTO, false))
            ACTION_HEARTBEAT -> heartbeat()
            ACTION_DEBUG_MOTION -> {
                // Debug builds only: lets the wake-up rule be exercised without a real motion sensor.
                if (io.github.wilderns.sleepsync.wear.BuildConfig.DEBUG) {
                    trace("debug motion trigger injected")
                    detector?.triggerMotion(System.currentTimeMillis())
                    applyDetectedState()
                }
            }
            ACTION_FLUSH -> flushAndStop()
            else -> {
                // System restart without an intent: resume only if the sleep window is open now.
                val schedule = SleepScheduleStore(this).load()
                val inWindow = schedule.enabled &&
                    ScheduleWindow.isWithin(schedule, SleepScheduler.currentMinuteOfDay())
                if (inWindow && !ChargingState.isCharging(this)) {
                    startTracking(auto = true)
                } else {
                    shutdown()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    private fun startTracking(auto: Boolean) {
        if (TrackingState.running.value) return
        if (!auto) StopState(this).clear()
        attachForeground()

        if (ChargingState.isCharging(this)) {
            TrackingState.charging.value = true
            TrackingState.status.value = getString(R.string.status_charging_refused)
            Log.i(TAG, "Start refused: the watch is charging")
            shutdown()
            return
        }
        TrackingState.charging.value = false

        val newDetector = SleepDetector()
        detector = newDetector
        lastAsleep = false
        motionCount = 0
        pulseCount = 0
        sessionStartedAt = System.currentTimeMillis()
        newDetector.begin(sessionStartedAt)

        val newCollector = SensorCollector(
            context = this,
            onVendorSleepState = { state ->
                trace("vendor sleep state=$state")
                // 6 is the firmware's own "awake" code. It is evidence, not a verdict: it has to hold
                // for ten minutes before the night ends, otherwise a single reporting blip at 22:03
                // would finish a night that had barely started.
                newDetector.noteVendorState(
                    awake = state == SensorCollector.VENDOR_STATE_AWAKE,
                    timestampMs = System.currentTimeMillis(),
                )
                applyDetectedState()
            },
            onSignificantMotion = { ts ->
                // One trigger is a stir, two within fifteen minutes are a wake-up. The detector decides.
                newDetector.triggerMotion(ts)
                applyDetectedState()
            },
            onMotion = { ts, magnitude ->
                newDetector.addMotion(ts, magnitude)
                motionCount++
                if (motionCount % 300 == 0) TrackingState.motionSamples.value = motionCount
                applyDetectedState()
            },
            onPulse = { ts, bpm ->
                newDetector.addPulse(ts, bpm)
                pulseCount++
                TrackingState.pulseSamples.value = pulseCount
            },
        )
        collector = newCollector
        val started = newCollector.start()

        // No wake lock here on purpose: the batched wake-up accelerometer wakes the CPU per batch.
        // Holding a PARTIAL_WAKE_LOCK for the whole night kept the device awake and drained it flat.
        registerPowerReceiver()
        TrackingState.asleep.value = false
        // DND is not applied here on purpose: it belongs to detected sleep, not to the schedule.
        syncDndWithDetection()

        TrackingState.running.value = true
        TrackingState.startedAtMs.value = sessionStartedAt
        lastLiveStateKey = null
        publishLiveState()
        // Tell Home Assistant the night began: state off until the detector confirms sleep.
        publishHa(false, null, 0)
        lastHeartbeatMs = 0L
        lastHeartWindowMs = 0L
        lastPulseSeen = 0
        dndReasserts = 0
        heartbeat()
        TrackingState.status.value = when {
            !started -> getString(R.string.status_no_accelerometer)
            !newCollector.hasHeartRate -> getString(R.string.status_no_heart_rate)
            auto -> getString(R.string.status_recording_auto)
            else -> getString(R.string.status_recording)
        }
        val missingPermissions = newCollector.missingSensorPermissions(this)
        if (missingPermissions.isNotEmpty()) {
            Log.w(TAG, "Sensor permissions missing: ${missingPermissions.joinToString()}")
        }
        Log.i(
            TAG,
            "Tracking started (auto=$auto), accelerometer=$started, heartRate=${newCollector.hasHeartRate}, " +
                "missingPermissions=${missingPermissions.joinToString()}",
        )
        trace(
            "start auto=$auto eventDriven=${newCollector.isEventDriven} " +
                "accel=${newCollector.hasAccelerometer} hr=${newCollector.hasHeartRate} " +
                "missingPerms=${missingPermissions.joinToString()}",
        )
    }

    /**
     * Turns Do not disturb on only while the detector is confident the wearer is asleep, and
     * restores the previous filter as soon as waking is confirmed or tracking stops.
     */
    /**
     * Publishes the detector's current verdict: UI state, trace line, the phone and DND.
     *
     * When a confirmed sleep ends, the night is over: the session is finished and delivered right
     * away instead of running until the window closes, and auto start is suppressed for the rest of
     * the window so the schedule does not begin a second session the same morning.
     */
    /**
     * True while the configured sleep window is open.
     *
     * Inside the window a night is one session: the window end finishes it, and a wake-up is only a
     * mark on it. The real night of 12-13 December had four wake-ups that lasted 14, 44, 36 minutes
     * and produced four sessions; the 44- and 36-minute ones are exactly why a plain "awake for fifteen
     * minutes ends the night" rule is not enough. Outside the window, or with no schedule at all,
     * staying awake for [SESSION_END_AWAKE_MS] is what ends the session.
     */
    private fun insideSleepWindow(): Boolean {
        val schedule = SleepScheduleStore(this).load()
        if (!schedule.enabled) return false
        return ScheduleWindow.isWithin(schedule, SleepScheduler.currentMinuteOfDay())
    }

    private fun applyDetectedState() {
        val activeDetector = detector ?: return
        if (activeDetector.asleep == lastAsleep) return
        val wasAsleep = lastAsleep
        lastAsleep = activeDetector.asleep
        TrackingState.asleep.value = lastAsleep
        Log.i(
            TAG,
            "Sleep state changed: asleep=$lastAsleep (asleep so far ${activeDetector.asleepTotalMs / 1000}s)",
        )
        trace("detected asleep=$lastAsleep")
        publishLiveState()
        publishDetectedState()

        if (wasAsleep && !lastAsleep) {
            // A wake-up is recorded, not obeyed. Ending the session here is what split one real night
            // into four: 21:00-21:26, 21:26-22:15, 22:35-00:18, 00:37-07:41. The night now continues
            // while the wearer is only stirring; heartbeat decides when being awake has lasted long
            // enough to be a morning (SESSION_END_AWAKE_MS).
            trace("woke up inside the night #${activeDetector.wakeCount}, session continues")
            TrackingState.status.value = getString(R.string.status_awake_tracking)
        } else if (!wasAsleep && lastAsleep) {
            trace("fell asleep again, session continues")
            TrackingState.status.value = getString(R.string.status_recording)
        }
    }

    /**
     * Publishes the current sleep state to Home Assistant.
     *
     * Goes out from the watch itself: with no Wear OS companion on the phone there is no Data Layer
     * node, so the phone never learns about the night anyway.
     */
    private fun publishHa(asleep: Boolean, sinceUtcMs: Long?, minutes: Int) {
        HomeAssistantPublisher.get(this).publish(asleep, sinceUtcMs, minutes)
    }

    /** Mirrors the detector's verdict into [publishHa]. */
    private fun publishDetectedState() {
        val activeDetector = detector
        val asleep = activeDetector?.asleep == true || lastAsleep
        val since = if (asleep) activeDetector?.asleepSinceMs else null
        val minutes = if (asleep && since != null) ((System.currentTimeMillis() - since) / 60_000L).toInt() else 0
        publishHa(asleep, since, minutes)
    }

    /** Sends the live state to the phone, but only when it actually differs from the last one. */
    private fun publishLiveState() {
        val activeDetector = detector
        val running = TrackingState.running.value
        val asleep = activeDetector?.asleep == true
        val since = activeDetector?.asleepSinceMs
        val battery = BatteryLevel.percent(this)
        val charging = ChargingState.isCharging(this)
        val wakes = activeDetector?.wakeCount ?: 0
        val key = listOf(running, asleep, since, battery, charging, wakes)
        if (key == lastLiveStateKey) return
        lastLiveStateKey = key
        val state = LiveSleepState(
            sessionRunning = running,
            asleep = asleep,
            sessionStartedUtcMs = TrackingState.startedAtMs.value,
            asleepSinceUtcMs = since,
            updatedAtUtcMs = System.currentTimeMillis(),
            batteryPercent = battery,
            charging = charging,
            wakeCount = wakes,
        )
        // The BLE bridge is the primary path: the watch has no internet of its own any more.
        val bridgeState = BridgeMessage.State(
            asleep = asleep,
            sinceUtcMs = since,
            minutes = if (asleep && since != null) ((System.currentTimeMillis() - since) / 60_000L).toInt() else 0,
            sessionRunning = running,
            atUtcMs = state.updatedAtUtcMs,
            batteryPercent = battery,
            charging = charging,
            wakeCount = wakes,
        )
        // Remembered so a reconnect can replay it: a snapshot sent while the phone was away would
        // otherwise be lost, and the phone's live card stayed a day old because of exactly that.
        TrackingState.liveBridgeState.value = bridgeState
        runCatching { BleBridgeServer.get(this).send(bridgeState) }
        workScope.launch {
            runCatching { LiveStateSender(this@SleepTrackingService).send(state) }
        }
    }

    /**
     * Keeps DND ours for as long as the night lasts, without fighting forever: the watch's own
     * scheduled night mode can end in the middle of a session and drop the filter, which is exactly
     * what happened at 07:15 on a real night. Capped per session so a deliberate user switch-off is
     * not wrestled with repeatedly.
     */
    private fun reassertDndIfOverridden() {
        if (!TrackingState.asleep.value) return
        if (dndReasserts >= MAX_DND_REASSERTS) return
        if (!DndController(this).reassertIfOverridden()) return
        dndReasserts++
        Log.i(TAG, "DND re-applied after an external change ($dndReasserts/$MAX_DND_REASSERTS)")
        trace("dnd re-applied after external change")
    }

    private fun syncDndWithDetection() {
        val dnd = DndController(this)
        val schedule = SleepScheduleStore(this).load()
        val asleep = detector?.asleep == true
        val shouldBeOn = schedule.dndWhileSleeping && asleep
        if (shouldBeOn && !dnd.isApplied()) {
            TrackingState.dndActive.value = dnd.enable()
            Log.i(TAG, "DND during sleep: ${TrackingState.dndActive.value} (sleep detected)")
        } else if (!shouldBeOn && dnd.isApplied()) {
            dnd.restore()
            TrackingState.dndActive.value = false
            Log.i(TAG, "DND restored: ${if (asleep) "switch is off" else "waking detected"}")
        } else {
            TrackingState.dndActive.value = dnd.isApplied()
        }
    }

    private fun stopTracking(reason: String? = null) {
        // A stop without a reason comes from the UI: remember it so the schedule does not restart
        // tracking immediately inside the same window.
        if (reason == null) StopState(this).markManualStop()
        trace("stop reason=${reason ?: "manual"}")
        val activeDetector = detector
        val wasRunning = TrackingState.running.value
        cancelHeartbeat()
        collector?.stop()
        collector = null
        releaseWakeLock()
        unregisterPowerReceiver()
        DndController(this).restore()
        TrackingState.dndActive.value = false
        TrackingState.running.value = false
        TrackingState.startedAtMs.value = null
        // Clear the detector first: the live state must not claim "asleep" for a finished session.
        val finishedAsleep = lastAsleep
        val finishedSince = if (finishedAsleep) detector?.asleepSinceMs else null
        val finishedMinutes = if (finishedSince != null) ((System.currentTimeMillis() - finishedSince) / 60_000L).toInt() else 0
        detector = null
        lastAsleep = false
        publishLiveState()
        publishHa(false, null, finishedMinutes)
        if (activeDetector != null && wasRunning) {
            val startedAt = sessionStartedAt
            workScope.launch {
                try {
                    finishSession(activeDetector, startedAt, System.currentTimeMillis(), reason)
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to finish the session", t)
                } finally {
                    shutdown()
                }
            }
        } else {
            TrackingState.status.value = reason ?: getString(R.string.status_stopped)
            shutdown()
        }
    }

    private suspend fun finishSession(detector: SleepDetector, startMs: Long, endMs: Long, reason: String?) {
        if (endMs - startMs < MIN_SESSION_MS) {
            val short = getString(R.string.status_short_session)
            TrackingState.status.value = reason?.let { "$it. $short" } ?: short
            SleepScheduler(this).applyCurrentState()
            return
        }
        // Brief wake lock: the session has to be built and handed to the Data Layer without the CPU
        // falling asleep in the middle. It is released in onDestroy.
        acquireWakeLock(SEND_WAKE_LOCK_MS)
        val session = detector.buildSession(UUID.randomUUID().toString(), startMs, endMs)
        Log.i(
            TAG,
            "Session ${session.sessionId}: motion=${detector.motionCount()}, pulse=${detector.pulseCount()}, " +
                "asleep=${session.asleepMs / 60_000} min of ${session.durationMs / 60_000} min",
        )
        // Hand the night to the phone over BLE first: the phone stores it and is the only device
        // with an internet connection. The Data Layer send below stays as a second, best-effort path.
        runCatching {
            BleBridgeServer.get(this).send(
                BridgeMessage.Session(
                    payload = BridgeJson.encodeSession(session),
                ),
            )
        }.onFailure { Log.w(TAG, "Cannot hand the session to the bridge", it) }
        val queue = PendingQueue(this)
        queue.add(session)
        TrackingState.pendingSessions.value = queue.size()
        TrackingState.status.value = getString(R.string.status_sending)
        val delivered = SleepSender(this).send(session)
        if (delivered) {
            val remaining = queue.all().filterNot { it.sessionId == session.sessionId }
            queue.replace(remaining)
            TrackingState.lastSyncMs.value = System.currentTimeMillis()
            TrackingState.status.value = getString(R.string.status_sent)
        } else {
            TrackingState.status.value = getString(R.string.status_queued)
        }
        TrackingState.pendingSessions.value = queue.size()
        SleepScheduler(this).applyCurrentState()
    }

    /**
     * Deliver the queue, then stop.
     *
     * A merely started service is killed as soon as the app goes idle ("Stopping service due to app
     * idle"), which cancels the send job mid-flight — that is how a finished night stayed stuck in
     * the queue. While delivery runs, the service therefore holds the foreground; it is dropped again
     * once the queue is handled and only when no session is being tracked.
     */
    private fun flushAndStop() {
        val trackingActive = detector != null
        Log.i(TAG, "Flush requested (tracking=$trackingActive)")
        if (!trackingActive) attachForeground()
        Log.i(TAG, "Flush foreground attached")
        workScope.launch {
            try {
                deliverQueue()
            } finally {
                if (!trackingActive) shutdown()
            }
        }
    }

    /** Retry delivery of everything queued so far (called from the UI). */
    private fun flushQueue() {
        workScope.launch { deliverQueue() }
    }

    /** Suspending body shared by the retry button and [flushAndStop]. */
    private suspend fun deliverQueue() {
        run {
            val queue = PendingQueue(this@SleepTrackingService)
            val sender = SleepSender(this@SleepTrackingService)
            val pending = queue.all()
            if (pending.isEmpty()) {
                TrackingState.status.value = getString(R.string.status_queue_empty)
                return
            }
            Log.i(TAG, "Flush: ${pending.size} queued")
            acquireWakeLock(SEND_WAKE_LOCK_MS)
            val left = try {
                pending.filterNot { sender.send(it) }
            } finally {
                releaseWakeLock()
            }
            Log.i(TAG, "Flush: ${pending.size - left.size} sent, ${left.size} left")
            queue.replace(left)
            TrackingState.pendingSessions.value = left.size
            TrackingState.status.value = if (left.isEmpty()) {
                getString(R.string.status_queue_sent)
            } else {
                getString(R.string.status_queue_partial)
            }
            if (left.size < pending.size) TrackingState.lastSyncMs.value = System.currentTimeMillis()
        }
    }

    private fun registerPowerReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, powerReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        powerReceiverRegistered = true
    }

    private fun unregisterPowerReceiver() {
        if (!powerReceiverRegistered) return
        runCatching { unregisterReceiver(powerReceiver) }
            .onFailure { Log.w(TAG, "Unable to unregister the power receiver", it) }
        powerReceiverRegistered = false
    }

    private fun attachForeground() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
            } else {
                0
            },
        )
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_sleep)
        .setContentTitle(getString(R.string.notification_title))
        .setContentText(getString(R.string.notification_text))
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        // Re-creating the channel with the same id updates its name after a locale change.
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepSync:finalize").apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /** Drops the foreground state and stops the service — only after saving and sending. */
    private fun shutdown() {
        Log.i(TAG, "Shutdown: dropping foreground and stopping")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy (tracking=${detector != null})")
        val activeDetector = detector
        if (activeDetector != null) {
            val endMs = System.currentTimeMillis()
            if (endMs - sessionStartedAt >= MIN_SESSION_MS) {
                val snapshot = activeDetector.buildSession(UUID.randomUUID().toString(), sessionStartedAt, endMs)
                // The process is going away: write synchronously, apply() would be lost.
                PendingQueue(this).add(snapshot, synchronous = true)
                TrackingState.pendingSessions.value = PendingQueue(this).size()
                Log.i(TAG, "onDestroy: partial session saved ${snapshot.sessionId}")
            }
        }
        cancelHeartbeat()
        collector?.stop()
        unregisterPowerReceiver()
        DndController(this).restore()
        TrackingState.dndActive.value = false
        releaseWakeLock()
        TrackingState.running.value = false
        workScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "io.github.wilderns.sleepsync.wear.START"
        const val ACTION_HEARTBEAT = "io.github.wilderns.sleepsync.wear.HEARTBEAT"
        const val ACTION_STOP = "io.github.wilderns.sleepsync.wear.STOP"
        const val ACTION_FLUSH = "io.github.wilderns.sleepsync.wear.FLUSH"
        const val ACTION_DEBUG_MOTION = "io.github.wilderns.sleepsync.wear.DEBUG_MOTION"
        const val EXTRA_AUTO = "auto"

        private const val CHANNEL_ID = "sleep_tracking"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "SleepTrackingService"
        private const val MIN_SESSION_MS = 10 * 60_000L
        private const val MAX_SESSION_MS = 12 * 60 * 60_000L
        private const val HEARTBEAT_MS = 5 * 60_000L
        private const val MIN_HEARTBEAT_GAP_MS = 60_000L
        private const val HEART_WINDOW_PERIOD_MS = 30 * 60_000L
        private const val MAX_DND_REASSERTS = 2
        private const val BATTERY_LOG_MS = 30 * 60_000L
        private const val RC_HEARTBEAT = 1005

        /** How long after a wake-up ended a night the window is checked again. */
        private const val REARM_MINUTES = 20

        /**
         * How long the wearer has to stay awake, outside the sleep window, before the night is over.
         *
         * Inside the window the night is one session whatever happens, so a wake-up at 03:00 does not
         * break it in two. Outside it — a manually started session, or a wake-up after the window has
         * closed — this is what ends the session. Fifteen minutes is the value the wearer picked.
         */
        private const val SESSION_END_AWAKE_MS = 15 * 60_000L
        private const val TRACE_FILE = "sleep_trace.txt"

        /** Upper bound for delivering a finished session; not held during tracking. */
        private const val SEND_WAKE_LOCK_MS = 3 * 60_000L

        /** Manual start from the UI. */
        fun start(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AUTO, false)
            context.startForegroundService(intent)
        }

        /**
         * Scheduled auto start.
         *
         * Called from the alarm receiver: an exact alarm firing grants the exemption from the
         * Android 12+ ban on starting a foreground service from the background.
         */
        fun startAuto(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AUTO, true)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.e("SleepTrackingService", "Failed to start auto tracking", it) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        /** Scheduled or charger-driven stop; safe even if the service is not running. */
        fun stopAuto(context: Context) {
            if (!TrackingState.running.value) return
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { Log.e("SleepTrackingService", "Failed to stop tracking", it) }
        }

        /** Retry delivery of the queued sessions. */
        fun flush(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_FLUSH)
            context.startService(intent)
        }
    }
}

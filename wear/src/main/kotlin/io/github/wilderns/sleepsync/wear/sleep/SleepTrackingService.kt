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
import android.os.Handler
import android.os.Looper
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
import io.github.wilderns.sleepsync.wear.BridgeApp
import io.github.wilderns.sleepsync.wear.TrackingState
import io.github.wilderns.sleepsync.wear.dnd.DndController
import io.github.wilderns.sleepsync.wear.dnd.PhoneMirrorDnd
import io.github.wilderns.sleepsync.wear.schedule.ChargingState
import io.github.wilderns.sleepsync.wear.schedule.ScheduleReceiver
import io.github.wilderns.sleepsync.wear.schedule.SleepScheduleStore
import io.github.wilderns.sleepsync.wear.schedule.SleepScheduler
import io.github.wilderns.sleepsync.wear.schedule.StopState
import io.github.wilderns.sleepsync.shared.LiveSleepState
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
    private var motionCount = 0
    private var powerReceiverRegistered = false
    private var screenReceiverRegistered = false
    private var stopping = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * A screen switched on is the wearer handling the watch: the stillness after it is not sleep,
     * and during a morning it keeps a rise candidate alive without needing a single accelerometer
     * batch (the watch stays quiet on the wrist while the phone is in use).
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_ON) return
            val activeDetector = detector ?: return
            activeDetector.noteScreenActivity(System.currentTimeMillis())
            trace("watch screen on (awake evidence)")
            finishIfGotUp()
        }
    }

    /**
     * Scope that is not tied to the service lifecycle.
     *
     * Stopping tracking must be able to save the session and send it to the phone, so
     * `stopSelf()` is only called after that work completes (see [stopTracking]).
     */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)


    /**
     * Periodic housekeeping driven by an inexact alarm so it survives Doze: advance the detector's
     * clock, keep DND in step, notice the charger and log the battery.
     * Five minutes is a compromise — every firing is a CPU wake-up.
     */
    private fun heartbeat() {
        if (!TrackingState.running.value) return
        // Steps confirmed the morning rise: the wearer is out of bed, so the night ends now instead
        // of waiting for the 15-minute awake timer or for the sleep window to close.
        if (finishIfGotUp()) return
        val now = System.currentTimeMillis()
        if (now - sessionStartedAt >= MAX_SESSION_MS) {
            trace("maximum session length reached, finishing the night")
            StopState(this).suppressAutoStartUntil(now + REARM_MINUTES * 60_000L)
            stopTracking(reason = getString(R.string.status_sleep_finished))
            return
        }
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
        if (finishIfGotUp()) return
        // Staying awake inside the window ends the night; stirring inside it does not. Fifteen
        // minutes of one unbroken awake stretch outside the window is a morning; earlier awake
        // stretches from the same night (an early false block woken before the main sleep) must
        // not shorten it. On 29 Dec the cumulative total counted a 55-minute afternoon-ish gap
        // from 00:32-01:27 and closed the night three minutes after the 07:36 wake.
        val awakeDetector = detector
        if (awakeDetector != null && !awakeDetector.asleep && TrackingState.running.value &&
            !insideSleepWindow()
        ) {
            val awakeMs = awakeDetector.currentAwakeMs(now)
            if (awakeMs >= SESSION_END_AWAKE_MS) {
                trace("awake for ${awakeMs / 60_000} min, finishing the night")
                StopState(this).suppressAutoStartUntil(now + REARM_MINUTES * 60_000L)
                trace("auto start in $REARM_MINUTES min (not a manual stop)")
                stopTracking(reason = getString(R.string.status_sleep_finished))
                return
            }
        }
        // The live state is also refreshed on every heartbeat so the phone's "asleep for N min"
        // stays current even when no sensor event happened.
        if (TrackingState.running.value) publishLiveState()
        // A state that never reached Home Assistant gets another chance while the service runs.
        syncDndWithDetection()
        reassertDndIfOverridden()
        if (ChargingState.isCharging(this)) {
            TrackingState.charging.value = true
            Log.i(TAG, "Watch is charging — finishing the session (periodic check)")
            stopTracking(reason = getString(R.string.status_charging_stopped))
            return
        }
        logBatteryOnceInAWhile()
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
     * Appends one line through the asynchronous [SleepTrace] writer.
     *
     * Logcat is a ring buffer in RAM: overnight, on a watch nobody can reach over Wi-Fi, it may be
     * recycled before anyone reads it. The external trace file survives; the worker thread keeps
     * file I/O off the sensor/main thread.
     */
    private fun trace(message: String) {
        SleepTrace.log(this, message)
    }

    /**
     * The phone's screen state while a session runs. It is a direct input to the detector, not just
     * the DND gate: on 22→23 Dec the phone was in use until 23:29 while the still wrist confirmed
     * sleep at 23:08. Timestamps travel with the message; a stale one (link was down) falls back to
     * the watch clock so a delayed event cannot rewrite a quiet stretch that already happened.
     */
    private fun handlePhoneScreen(screenOn: Boolean, atUtcMs: Long) {
        val now = System.currentTimeMillis()
        val at = atUtcMs.takeIf { it in (now - PHONE_EVENT_MAX_AGE_MS)..(now + PHONE_CLOCK_SKEW_MS) } ?: now
        val activeDetector = detector
        trace("phone screen ${if (screenOn) "on" else "off"} at=$at (now=$now)")
        if (activeDetector == null) return
        activeDetector.notePhoneScreen(screenOn, at)
        applyDetectedState()
        finishIfGotUp()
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
        serviceInstance = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopTracking(reason = intent.getStringExtra(EXTRA_STOP_REASON))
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
                // System restart without an intent: resume only if the sleep window is still open,
                // the watch is not charging, and the wearer has not manually stopped this window.
                val schedule = SleepScheduleStore(this).load()
                if (SleepScheduler(this).canAutoStart(schedule)) {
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
        if (stopping) {
            Log.i(TAG, "Start ignored: the previous session is still finishing")
            return
        }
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

        val newDetector = SleepDetector(onEvent = { trace(it) })
        detector = newDetector
        lastAsleep = false
        motionCount = 0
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
                finishIfGotUp()
            },
            onStep = { ts, count ->
                // Hardware pedometer: the only signal a still, awake body cannot fake. Steps while
                // asleep confirm the wake-up at once; a step burst after it is the morning rise.
                newDetector.noteSteps(count, ts)
                applyDetectedState()
                finishIfGotUp()
            },
            onMotion = { ts, magnitude ->
                newDetector.addMotion(ts, magnitude)
                motionCount++
                if (motionCount % 300 == 0) TrackingState.motionSamples.value = motionCount
                applyDetectedState()
            },
        )
        collector = newCollector
        val started = newCollector.start()
        if (!started) {
            Log.w(TAG, "Refusing to track: no active motion source (permissions or sensor missing)")
            newCollector.stop()
            collector = null
            detector = null
            TrackingState.running.value = false
            TrackingState.status.value = getString(R.string.status_no_accelerometer)
            shutdown()
            return
        }

        // No wake lock here on purpose: the batched wake-up accelerometer wakes the CPU per batch.
        // Holding a PARTIAL_WAKE_LOCK for the whole night kept the device awake and drained it flat.
        registerPowerReceiver()
        registerScreenReceiver()
        TrackingState.asleep.value = false
        // DND is not applied here on purpose: it belongs to detected sleep, not to the schedule.
        syncDndWithDetection()

        TrackingState.running.value = true
        TrackingState.startedAtMs.value = sessionStartedAt
        lastLiveStateKey = null
        publishLiveState()
        lastHeartbeatMs = 0L
        dndReasserts = 0
        heartbeat()
        TrackingState.status.value = when {
            !started -> getString(R.string.status_no_accelerometer)
            auto -> getString(R.string.status_recording_auto)
            else -> getString(R.string.status_recording)
        }
        val missingPermissions = newCollector.missingSensorPermissions(this)
        if (missingPermissions.isNotEmpty()) {
            Log.w(TAG, "Sensor permissions missing: ${missingPermissions.joinToString()}")
        }
        Log.i(
            TAG,
            "Tracking started (auto=$auto), accelerometer=$started, " +
                "missingPermissions=${missingPermissions.joinToString()}",
        )
        trace(
            "start auto=$auto eventDriven=${newCollector.isEventDriven} " +
                "accel=${newCollector.hasAccelerometer} " +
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

        if (wasAsleep && !lastAsleep) {
            // A wake-up is recorded, not obeyed. Ending the session here is what split one real night
            // into four: 21:00-21:26, 21:26-22:15, 22:35-00:18, 00:37-07:41. The night now continues
            // while the wearer is only stirring; heartbeat or the morning rise decides when it ends.
            trace("woke up inside the night #${activeDetector.wakeCount}, session continues")
            TrackingState.status.value = getString(R.string.status_awake_tracking)
            // The wake-up ends the sleep's DND on both sides right here, not at the next heartbeat:
            // restore the session's own DND and drop a phone-mirrored one the watch was holding.
            PhoneMirrorDnd.release(this)
            syncDndWithDetection()
            (application as? BridgeApp)?.publishQuietNow()
        } else if (!wasAsleep && lastAsleep) {
            trace("fell asleep again, session continues")
            TrackingState.status.value = getString(R.string.status_recording)
            syncDndWithDetection()
            (application as? BridgeApp)?.publishQuietNow()
        }
    }

    /**
     * Ends the night when the detector says the wearer got out of bed: steps after the wake-up,
     * awake long enough, still active. Returning to bed clears the candidate first, so a night-time
     * trip to the bathroom does not finish the night.
     */
    private fun finishIfGotUp(): Boolean {
        if (!TrackingState.running.value) return false
        val activeDetector = detector ?: return false
        if (activeDetector.asleep) return false
        val upAt = activeDetector.gotUpAtMs ?: return false
        val now = System.currentTimeMillis()
        val awakeMin = activeDetector.awakeTotalMs(now) / 60_000L
        Log.i(TAG, "Got up at ${clock(upAt)} (awake ${awakeMin} min): finishing the night")
        trace("got up at ${clock(upAt)}, finishing the night")
        StopState(this).suppressAutoStartUntil(now + REARM_MINUTES * 60_000L)
        trace("auto start in $REARM_MINUTES min (not a manual stop)")
        stopTracking(reason = getString(R.string.status_got_up))
        return true
    }

    private fun clock(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

    /**
     * Publishes the live state to [publishLiveState] — the only sleep-state output of the watch now
     * that the phone owns the Home Assistant connection over the BLE bridge.
     */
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
            sessionStartedUtcMs = if (running) TrackingState.startedAtMs.value else null,
            atUtcMs = state.updatedAtUtcMs,
            batteryPercent = battery,
            charging = charging,
            wakeCount = wakes,
        )
        // Remembered so a reconnect can replay it: a snapshot sent while the phone was away would
        // otherwise be lost, and the phone's live card stayed a day old because of exactly that.
        TrackingState.liveBridgeState.value = bridgeState
        runCatching { BleBridgeServer.get(this).send(bridgeState) }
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
        val now = System.currentTimeMillis()
        val since = detector?.asleepSinceMs
        // DND belongs to a night that is well under way, not to the first ten quiet minutes: the wearer
        // may still be awake in bed with the phone (DND went on at 22:20 on 16→17 Dec).
        val armed = DndGate.shouldArmDnd(
            asleep = asleep,
            asleepSinceUtcMs = since,
            phoneUsedAtUtcMs = TrackingState.phoneUsedAtMs.value,
            nowUtcMs = now,
        )
        val shouldBeOn = schedule.dndWhileSleeping && armed
        if (shouldBeOn && !dnd.isApplied()) {
            TrackingState.dndActive.value = dnd.enable()
            Log.i(TAG, "DND during sleep: ${TrackingState.dndActive.value} (asleep ${(now - (since ?: now)) / 60_000L} min, phone quiet)")
            trace("dnd armed after ${(now - (since ?: now)) / 60_000L} min asleep")
        } else if (!shouldBeOn && dnd.isApplied()) {
            dnd.restore()
            TrackingState.dndActive.value = false
            Log.i(TAG, "DND restored: ${if (asleep) "switch is off" else "waking detected"}")
        } else {
            TrackingState.dndActive.value = dnd.isApplied()
        }
    }

    private fun stopTracking(reason: String? = null) {
        if (stopping) return
        stopping = true
        // A stop without a reason comes from the UI: remember it so the schedule does not restart
        // tracking immediately inside the same window.
        if (reason == null) StopState(this).markManualStop()
        trace("stop reason=${reason ?: "manual"}")
        val activeDetector = detector
        val wasRunning = TrackingState.running.value
        val endedAt = System.currentTimeMillis()
        activeDetector?.finalizeGotUpAtSessionEnd(endedAt)
        cancelHeartbeat()
        collector?.stop()
        collector = null
        releaseWakeLock()
        unregisterPowerReceiver()
        unregisterScreenReceiver()
        DndController(this).restore()
        TrackingState.dndActive.value = false
        // A DND the phone mirrored onto the watch ends with the night too.
        PhoneMirrorDnd.release(this)
        TrackingState.running.value = false
        // The night is over, so the DND it owned is over too: tell the phone right away instead of
        // waiting for the next reconnect (the gated report flips without a filter broadcast).
        (application as? BridgeApp)?.publishQuietNow()
        TrackingState.startedAtMs.value = null
        // Clear the detector first: the live state must not claim "asleep" for a finished session.
        detector = null
        lastAsleep = false
        publishLiveState()
        if (activeDetector != null && wasRunning) {
            val startedAt = sessionStartedAt
            workScope.launch {
                try {
                    finishSession(activeDetector, startedAt, endedAt, reason)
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
            "Session ${session.sessionId}: motion=${detector.motionCount()}, " +
                "asleep=${session.asleepMs / 60_000} min of ${session.durationMs / 60_000} min",
        )
        // The bridge outbox is the only queue: a session leaves it when the phone acknowledges it,
        // so "queued" and "sent" are decided by the phone's answer rather than by a local write.
        val bridge = BleBridgeServer.get(this)
        runCatching {
            // The outbox has to reach disk before this service shuts down and the process may die.
            bridge.send(
                BridgeMessage.Session(payload = BridgeJson.encodeSession(session)),
                synchronous = true,
            )
        }.onFailure { Log.w(TAG, "Cannot hand the session to the bridge", it) }
        TrackingState.pendingSessions.value = bridge.pending()
        TrackingState.status.value = getString(R.string.status_queued)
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

    /** Body shared by the retry button and [flushAndStop]. */
    private suspend fun deliverQueue() {
        run {
            val bridge = BleBridgeServer.get(this@SleepTrackingService)
            val pending = bridge.pending()
            if (pending == 0) {
                TrackingState.status.value = getString(R.string.status_queue_empty)
                return
            }
            Log.i(TAG, "Flush: $pending queued")
            acquireWakeLock(SEND_WAKE_LOCK_MS)
            val left = try {
                // Ask the bridge to flush on its main handler and wait for that pass: calling the
                // fire-and-forget flush() and reading pending() immediately reported "0 sent" and let
                // flushAndStop destroy the service before the flush had run.
                bridge.flushAndWait()
                bridge.pending()
            } finally {
                releaseWakeLock()
            }
            Log.i(TAG, "Flush: ${pending - left} sent, $left left")
            TrackingState.pendingSessions.value = left
            TrackingState.status.value = if (left == 0) {
                getString(R.string.status_queue_sent)
            } else {
                getString(R.string.status_queue_partial)
            }
            if (left < pending) TrackingState.lastSyncMs.value = System.currentTimeMillis()
        }
    }

    private fun registerPowerReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(this, powerReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        powerReceiverRegistered = true
    }

    private fun unregisterPowerReceiver() {
        if (!powerReceiverRegistered) return
        runCatching { unregisterReceiver(powerReceiver) }
            .onFailure { Log.w(TAG, "Unable to unregister the power receiver", it) }
        powerReceiverRegistered = false
    }

    /**
     * ACTION_SCREEN_ON is a system broadcast, hence exported. Registered only while a night runs:
     * every screen-on on the wrist is the wearer (a glance, an alarm, the morning), while the phone
     * side sends its own screen-on over the BLE bridge.
     */
    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        screenReceiverRegistered = runCatching {
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_EXPORTED,
            )
        }.isSuccess
        Log.i(TAG, "Watch screen receiver registered=$screenReceiverRegistered")
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
            .onFailure { Log.w(TAG, "Unable to unregister the screen receiver", it) }
        screenReceiverRegistered = false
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
        // A tracking notice is bookkeeping, not an event: it must appear without a buzz or a chime,
        // otherwise starting a night wakes the wearer it is supposed to be watching.
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setDefaults(0)
        .setVibrate(null)
        .setSound(null)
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
        // A channel keeps the sound it was created with, and the first one was born with the system
        // sound; deleting and recreating the same id brought the old sound back, and an OEM build
        // buzzed it even at LOW importance. A fresh id is the only way to get silent settings, so
        // the old channel is dropped and its silent replacement takes over.
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            // Sounded and vibrating channels cannot be muted afterwards from the app, and an OEM
            // build may still buzz a LOW channel: silence it at creation instead of hoping.
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            vibrationPattern = null
        }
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
                // The process is going away: the outbox write has to be committed, not applied.
                runCatching {
                    BleBridgeServer.get(this).send(
                        BridgeMessage.Session(payload = BridgeJson.encodeSession(snapshot)),
                        synchronous = true,
                    )
                }.onFailure { Log.w(TAG, "Cannot queue the partial session", it) }
                Log.i(TAG, "onDestroy: partial session saved ${snapshot.sessionId}")
            }
        }
        cancelHeartbeat()
        collector?.stop()
        unregisterPowerReceiver()
        unregisterScreenReceiver()
        mainHandler.removeCallbacksAndMessages(null)
        DndController(this).restore()
        TrackingState.dndActive.value = false
        PhoneMirrorDnd.release(this)
        releaseWakeLock()
        TrackingState.running.value = false
        serviceInstance = null
        workScope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var serviceInstance: SleepTrackingService? = null

        /** Phone screen report from the bridge; the detector uses it only while a night runs. */
        fun onPhoneScreen(screenOn: Boolean, atUtcMs: Long) {
            val service = serviceInstance ?: return
            // GATT callbacks arrive on a Binder thread; the detector and sensor callbacks live on the
            // main thread, so marshal the report there instead of mutating the detector concurrently.
            service.mainHandler.post { service.handlePhoneScreen(screenOn, atUtcMs) }
        }

        const val ACTION_START = "io.github.wilderns.sleepsync.wear.START"
        const val ACTION_HEARTBEAT = "io.github.wilderns.sleepsync.wear.HEARTBEAT"
        const val ACTION_STOP = "io.github.wilderns.sleepsync.wear.STOP"
        const val ACTION_FLUSH = "io.github.wilderns.sleepsync.wear.FLUSH"
        const val ACTION_DEBUG_MOTION = "io.github.wilderns.sleepsync.wear.DEBUG_MOTION"
        const val EXTRA_AUTO = "auto"
        const val EXTRA_STOP_REASON = "stop_reason"

        private const val CHANNEL_ID = "sleep_tracking_silent"
        /** The channel earlier builds created with the system sound; dropped in [createChannel]. */
        private const val LEGACY_CHANNEL_ID = "sleep_tracking"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "SleepTrackingService"
        private const val MIN_SESSION_MS = 10 * 60_000L
        private const val MAX_SESSION_MS = 12 * 60 * 60_000L
        private const val HEARTBEAT_MS = 5 * 60_000L
        private const val MIN_HEARTBEAT_GAP_MS = 60_000L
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

        /** Phone screen timestamps older than this are treated as "now" (delayed bridge replay). */
        private const val PHONE_EVENT_MAX_AGE_MS = 5 * 60_000L
        private const val PHONE_CLOCK_SKEW_MS = 60_000L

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

        /**
         * Scheduled or charger-driven stop; safe even if the service is not running.
         *
         * The reason travels with the intent so a scheduled window end is not reported (and
         * remembered) as the wearer's manual stop, which it was until 25→26 Dec.
         */
        fun stopAuto(context: Context, reason: String? = null) {
            if (!TrackingState.running.value) return
            val intent = Intent(context, SleepTrackingService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_REASON, reason)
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

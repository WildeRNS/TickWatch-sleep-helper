package io.github.wilderns.sleepsync.wear.sleep

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlin.math.sqrt

/**
 * Collects watch sensor data in the cheapest way this hardware allows.
 *
 * A continuously registered accelerometer is unaffordable here: this firmware reports
 * `maxDelay = 1 s`, so sensor-hub batching never engages (`selected batching = 0 ms`) and every
 * sample wakes the CPU — measured at 12 %/hour overnight, a flat watch by morning. Registering it as
 * a wake-up sensor with a requested latency therefore changes nothing; the framework passes
 * `max_latency = 0` to the HAL.
 *
 * The scheme used instead is event-driven:
 *  - `TYPE_SIGNIFICANT_MOTION` is armed as a one-shot hardware trigger: practically free while the
 *    wearer is still, and it fires exactly when real movement happens;
 *  - each trigger opens a short [BURST_MS] measurement window, registers the accelerometer only for
 *    that window to get a movement magnitude, then unregisters and re-arms the trigger;
 *  - PPG is opened on demand by the service ([openHeartWindow]) for [HEART_WINDOW_MS] at a time.
 *
 * If a device has no significant-motion sensor, the accelerometer is streamed at 1 Hz instead: the
 * feature keeps working, at the cost of battery.
 */
class SensorCollector(
    context: Context,
    private val onMotion: (timestampMs: Long, magnitude: Float) -> Unit,
    private val onPulse: (timestampMs: Long, bpm: Int) -> Unit,
    private val onSignificantMotion: (timestampMs: Long) -> Unit,
    private val onVendorSleepState: (state: Int) -> Unit = {},
) : SensorEventListener, TriggerEventListener() {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val significantSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private var accelSensor: Sensor? = null
    private var heartSensor: Sensor? = null

    private var running = false
    private var burstActive = false
    private var streaming = false
    private var heartRegistered = false
    private var heartBeats = 0
    private var heartWakeLock: PowerManager.WakeLock? = null
    private var armed = false
    private var vendorSleepState = Int.MIN_VALUE

    val hasAccelerometer: Boolean get() = accelSensor != null
    val hasHeartRate: Boolean get() = heartSensor != null

    /**
     * Whether the wearer actually allowed the sensors.
     *
     * A revoked runtime permission does not remove the sensor: the app keeps advertising
     * `heartRate=true` while every registration quietly returns false, and a whole night is recorded
     * with no pulse and no wake-ups. Naming the missing permission at start is what makes that visible.
     */
    fun missingSensorPermissions(context: Context): List<String> {
        val needed = listOf(
            android.Manifest.permission.BODY_SENSORS,
            android.Manifest.permission.ACTIVITY_RECOGNITION,
        )
        return needed.filter {
            context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }
    val isEventDriven: Boolean get() = significantSensor != null

    fun start(): Boolean {
        if (running) return true
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        // Wake-up variant first: without it a window opened while the watch dozes collects nothing,
        // because the CPU sleeps through the whole sixty seconds (measured overnight: 0 beats).
        heartSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
        val accel = accelSensor ?: return false.also { Log.w(TAG, "No accelerometer") }

        running = true
        if (significantSensor != null) {
            armed = sensorManager.requestTriggerSensor(this, significantSensor)
            Log.i(
                TAG,
                "Significant-motion trigger armed=$armed; accelerometer only inside ${BURST_MS / 1000}s bursts",
            )
        } else {
            streaming = sensorManager.registerListener(this, accel, STREAM_PERIOD_US)
            Log.w(TAG, "No significant-motion sensor: streaming accelerometer at 1 Hz (streaming=$streaming)")
        }
        Log.i(TAG, "Heart rate: ${HEART_WINDOW_MS / 1000}s window, opened on demand")
        registerVendorSleepSensors()
        return true
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        closeHeartWindow()
        releaseCpu()
        endBurst()
        if (streaming) {
            sensorManager.unregisterListener(this)
            streaming = false
        }
        if (armed) {
            significantSensor?.let { sensorManager.cancelTriggerSensor(this, it) }
            armed = false
        }
    }

    /** Opens one PPG window; it closes itself after [HEART_WINDOW_MS]. */
    fun openHeartWindow() {
        val sensor = heartSensor ?: return
        if (!running || heartRegistered) return
        heartBeats = 0
        holdCpuForTheWindow()
        heartRegistered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        Log.i(TAG, "Heart-rate window opened: registered=$heartRegistered, wakeup=${sensor.isWakeUpSensor}")
        handler.postDelayed({ closeHeartWindow() }, HEART_WINDOW_MS)
    }

    private fun closeHeartWindow() {
        if (heartRegistered) sensorManager.unregisterListener(this, heartSensor)
        heartRegistered = false
        releaseCpu()
        Log.i(TAG, "Heart-rate window closed with $heartBeats beats")
    }

    /**
     * Keeps the CPU awake for the length of a PPG window.
     *
     * A sixty-second window inside device Doze never collects a beat: the handler that closes it and
     * the sensor callbacks themselves only run while the CPU is up, so overnight the windows opened
     * and closed with nothing in them. The lock is bounded by the window, so it cannot outlive it.
     */
    private fun holdCpuForTheWindow() {
        if (heartWakeLock?.isHeld == true) return
        heartWakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:heart-window")
            ?.apply {
                setReferenceCounted(false)
                runCatching { acquire(HEART_WINDOW_MS + 5_000L) }
                    .onFailure { Log.w(TAG, "Could not hold the CPU for the PPG window", it) }
            }
    }

    private fun releaseCpu() {
        heartWakeLock?.let { lock ->
            if (lock.isHeld) runCatching { lock.release() }
        }
    }

    override fun onTrigger(event: TriggerEvent) {
        if (!running) return
        armed = false
        Log.i(TAG, "Significant motion detected — measuring ${BURST_MS / 1000}s")
        onSignificantMotion(System.currentTimeMillis())
        startBurst()
    }

    private fun startBurst() {
        val accel = accelSensor ?: return
        if (burstActive) return
        burstActive = sensorManager.registerListener(this, accel, BURST_PERIOD_US)
        handler.postDelayed({
            endBurst()
            rearm()
        }, BURST_MS)
    }

    private fun endBurst() {
        if (!burstActive) return
        sensorManager.unregisterListener(this, accelSensor)
        burstActive = false
    }

    private fun rearm() {
        if (!running) return
        val sensor = significantSensor ?: return
        armed = sensorManager.requestTriggerSensor(this, sensor)
    }

    /**
     * The watch exposes its own sleep sensors from the pixart hub — `mobvoi_sleep` (33171123) and
     * `mobvoi_ticmotion_sleep` (33171126) — with no permission attached and `reportingMode=on-change`,
     * so they cost nothing to listen to. Each event carries sixteen floats; the first one is the state
     * code the firmware publishes (observed `6` while awake). Values are surfaced through
     * [onVendorSleepState] so the meaning can be established from real nights before the app relies on
     * it for anything.
     */
    private fun registerVendorSleepSensors() {
        VENDOR_SLEEP_SENSOR_TYPES.forEach { type ->
            val sensor = sensorManager.getDefaultSensor(type)
            if (sensor == null) {
                Log.w(TAG, "Vendor sleep sensor type $type is not available")
                return@forEach
            }
            val registered = sensorManager.registerListener(
                vendorListener,
                sensor,
                SensorManager.SENSOR_DELAY_NORMAL,
            )
            Log.i(
                TAG,
                "Vendor sleep sensor ${sensor.name.trim()} type=$type registered=$registered " +
                    "reportingMode=${sensor.reportingMode}",
            )
        }
    }

    private val vendorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val state = event.values.firstOrNull()?.toInt() ?: return
            if (state != vendorSleepState) {
                vendorSleepState = state
                Log.i(TAG, "Vendor sleep state: $state")
                onVendorSleepState(state)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val v = event.values
                val magnitude = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                onMotion(System.currentTimeMillis(), magnitude)
            }
            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull()?.toInt() ?: return
                if (bpm > 0) {
                    heartBeats++
                    onPulse(System.currentTimeMillis(), bpm)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "SensorCollector"

        /** 1 Hz inside a burst: a movement magnitude does not need 50 samples per second. */
        private const val BURST_PERIOD_US = 1_000_000

        /** Same rate for the no-trigger fallback stream. */
        private const val STREAM_PERIOD_US = 1_000_000

        /** How long one burst measures after a significant-motion trigger. */
        private const val BURST_MS = 45_000L

        /** PPG measurement window opened by the service heartbeat. */
        const val HEART_WINDOW_MS = 60_000L

        /** Mobvoi vendor sleep sensors, see [registerVendorSleepSensors]. */
        private val VENDOR_SLEEP_SENSOR_TYPES = listOf(33171123, 33171126)

        /** The value `mobvoi_sleep` publishes while the wearer is awake; 7–10 are sleep codes. */
        const val VENDOR_STATE_AWAKE = 6
    }
}

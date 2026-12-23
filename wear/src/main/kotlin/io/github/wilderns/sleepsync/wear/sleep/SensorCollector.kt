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
 *  - no PPG at all: the heart rate only decorated the stored session and no decision used it, while
 *    the optical sensor plus a wake lock costs power and needs the permission whose `foreground`
 *    app-op silently refuses background registrations.
 *
 * If a device has no significant-motion sensor, the accelerometer is streamed at 1 Hz instead: the
 * feature keeps working, at the cost of battery.
 */
class SensorCollector(
    context: Context,
    private val onMotion: (timestampMs: Long, magnitude: Float) -> Unit,
    private val onSignificantMotion: (timestampMs: Long) -> Unit,
    private val onVendorSleepState: (state: Int) -> Unit = {},
    /** Hardware pedometer events: a walk is the one signal that cannot be a still, awake body. */
    private val onStep: (timestampMs: Long, count: Int) -> Unit = { _, _ -> },
) : SensorEventListener, TriggerEventListener() {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val significantSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private var accelSensor: Sensor? = null

    private var running = false
    private var burstActive = false
    private var streaming = false

    private var armed = false
    private var vendorSleepState = Int.MIN_VALUE
    private val registeredVendorSensors = ArrayList<Sensor>()
    private var stepSensor: Sensor? = null
    private var stepCounterSensor: Sensor? = null
    private var stepRegistered = false
    private var lastStepCounter: Float? = null

    val hasAccelerometer: Boolean get() = accelSensor != null

    /**
     * Whether the wearer actually allowed motion recognition.
     *
     * A revoked permission does not remove the sensor: the trigger simply never arms and a whole night
     * is recorded with no wake-ups. Naming the missing permission at start is what makes that visible.
     */
    fun missingSensorPermissions(context: Context): List<String> =
        listOf(android.Manifest.permission.ACTIVITY_RECOGNITION).filter {
            context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    val isEventDriven: Boolean get() = significantSensor != null

    fun start(): Boolean {
        if (running) return true
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val accel = accelSensor ?: return false.also { Log.w(TAG, "No accelerometer") }

        running = true
        val motionReady: Boolean
        if (significantSensor != null) {
            armed = sensorManager.requestTriggerSensor(this, significantSensor)
            Log.i(
                TAG,
                "Significant-motion trigger armed=$armed; accelerometer only inside ${BURST_MS / 1000}s bursts",
            )
            if (!armed) {
                // A revoked ACTIVITY_RECOGNITION makes requestTriggerSensor return false without an
                // exception. Falling back to the 1 Hz stream is better than recording an all-empty
                // night as sleep, and still lets the user see the no-accelerometer status.
                streaming = sensorManager.registerListener(this, accel, STREAM_PERIOD_US)
                Log.w(TAG, "Significant-motion unavailable, streaming accelerometer at 1 Hz (streaming=$streaming)")
            }
            motionReady = armed || streaming
        } else {
            streaming = sensorManager.registerListener(this, accel, STREAM_PERIOD_US)
            Log.w(TAG, "No significant-motion sensor: streaming accelerometer at 1 Hz (streaming=$streaming)")
            motionReady = streaming
        }
        registerVendorSleepSensors()
        registerStepSensor()
        if (!motionReady) {
            Log.w(TAG, "No motion source is active; refusing to report a night as tracked")
            stop()
        }
        return motionReady
    }


    /**
     * The Mobvoi pedometer (`mobvoi_fit_algo_pedometer`) exposes a hardware step detector; it needs
     * ACTIVITY_RECOGNITION, the same permission the significant-motion trigger needs. It stays
     * silent while the wearer lies still and fires once per step when they walk, so it costs no
     * CPU during sleep and gives the morning rise a signal the accelerometer alone cannot provide.
     */
    private fun registerStepSensor() {
        val detector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        if (detector != null) {
            stepSensor = detector
            stepRegistered = sensorManager.registerListener(this, detector, SensorManager.SENSOR_DELAY_NORMAL)
            Log.i(TAG, "Step detector registered=$stepRegistered (${detector.name.trim()})")
            return
        }
        val counter = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
        if (counter != null) {
            stepCounterSensor = counter
            stepRegistered = sensorManager.registerListener(this, counter, SensorManager.SENSOR_DELAY_NORMAL)
            Log.i(TAG, "No step detector; step counter registered=$stepRegistered (${counter.name.trim()})")
        } else {
            Log.w(TAG, "No step detector or step counter on this watch")
        }
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        endBurst()
        if (stepRegistered) {
            stepSensor?.let { sensorManager.unregisterListener(this, it) }
            stepCounterSensor?.let { sensorManager.unregisterListener(this, it) }
            stepRegistered = false
            stepSensor = null
            stepCounterSensor = null
            lastStepCounter = null
        }
        if (streaming) {
            sensorManager.unregisterListener(this)
            streaming = false
        }
        if (armed) {
            significantSensor?.let { sensorManager.cancelTriggerSensor(this, it) }
            armed = false
        }
        // These sensors stay registered for the process if they are not explicitly removed; after a
        // second session every vendor event would arrive twice and the old collector would stay alive.
        registeredVendorSensors.forEach { sensor -> sensorManager.unregisterListener(vendorListener, sensor) }
        registeredVendorSensors.clear()
        vendorSleepState = Int.MIN_VALUE
        burstActive = false
        lastStepCounter = null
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
            if (registered) registeredVendorSensors += sensor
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
            Sensor.TYPE_STEP_DETECTOR -> {
                val count = event.values.firstOrNull()?.toInt()?.coerceAtLeast(1) ?: 1
                onStep(System.currentTimeMillis(), count)
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val total = event.values.firstOrNull() ?: return
                val previous = lastStepCounter
                lastStepCounter = total
                if (previous != null) {
                    val delta = (total - previous).toInt()
                    if (delta > 0) onStep(System.currentTimeMillis(), delta)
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

        /** Mobvoi vendor sleep sensors, see [registerVendorSleepSensors]. */
        private val VENDOR_SLEEP_SENSOR_TYPES = listOf(33171123, 33171126)

        /** The value `mobvoi_sleep` publishes while the wearer is awake; 7–10 are sleep codes. */
        const val VENDOR_STATE_AWAKE = 6
    }
}

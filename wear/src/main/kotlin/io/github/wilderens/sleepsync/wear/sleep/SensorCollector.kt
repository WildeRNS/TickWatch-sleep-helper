package io.github.wilderens.sleepsync.wear.sleep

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
) : SensorEventListener, TriggerEventListener() {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private val significantSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private var accelSensor: Sensor? = null
    private var heartSensor: Sensor? = null

    private var running = false
    private var burstActive = false
    private var streaming = false
    private var heartRegistered = false
    private var armed = false

    val hasAccelerometer: Boolean get() = accelSensor != null
    val hasHeartRate: Boolean get() = heartSensor != null
    val isEventDriven: Boolean get() = significantSensor != null

    fun start(): Boolean {
        if (running) return true
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        heartSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)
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
        return true
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        closeHeartWindow()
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
        heartRegistered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        Log.d(TAG, "Heart-rate window opened: $heartRegistered")
        handler.postDelayed({ closeHeartWindow() }, HEART_WINDOW_MS)
    }

    private fun closeHeartWindow() {
        if (!heartRegistered) return
        sensorManager.unregisterListener(this, heartSensor)
        heartRegistered = false
        Log.d(TAG, "Heart-rate window closed")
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

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val v = event.values
                val magnitude = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                onMotion(System.currentTimeMillis(), magnitude)
            }
            Sensor.TYPE_HEART_RATE -> {
                val bpm = event.values.firstOrNull()?.toInt() ?: return
                if (bpm > 0) onPulse(System.currentTimeMillis(), bpm)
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
    }
}

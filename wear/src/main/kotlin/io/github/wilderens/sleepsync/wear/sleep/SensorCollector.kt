package io.github.wilderens.sleepsync.wear.sleep

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.sqrt

/**
 * Collects raw watch sensor data: accelerometer (movement) and PPG heart rate.
 *
 * Battery is the hard constraint here. Two rules follow from it:
 *  - the accelerometer is registered with sensor-hub **batching** ([ACCEL_BATCH_LATENCY_US]) at 1 Hz,
 *    so the hardware FIFO collects samples and the CPU wakes once per batch instead of streaming
 *    samples into a held wake lock. The wake-up accelerometer variant is used on purpose: its batch
 *    full interrupt is what wakes the CPU, which does not happen for a non-wake-up sensor while the
 *    device sleeps;
 *  - PPG runs in windows of [HEART_WINDOW_MS] every [HEART_PERIOD_MS] (15 min) — continuous optical
 *    heart rate would cost more than everything else together.
 *
 * If there is no heart-rate sensor (or no BODY_SENSORS permission), movement is still collected and
 * the detector works on the accelerometer alone.
 */
class SensorCollector(
    context: Context,
    private val onMotion: (timestampMs: Long, magnitude: Float) -> Unit,
    private val onPulse: (timestampMs: Long, bpm: Int) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private var accelSensor: Sensor? = null
    private var heartSensor: Sensor? = null
    private var running = false
    private var heartRegistered = false

    val hasAccelerometer: Boolean get() = accelSensor != null
    val hasHeartRate: Boolean get() = heartSensor != null

    private val heartCycle = object : Runnable {
        override fun run() {
            if (!running) return
            registerHeart()
            handler.postDelayed({ unregisterHeart() }, HEART_WINDOW_MS)
            handler.postDelayed(this, HEART_PERIOD_MS)
        }
    }

    fun start(): Boolean {
        // Prefer the wake-up variant so batched data is actually delivered while the CPU sleeps.
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        heartSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)

        val accel = accelSensor ?: return false.also { Log.w(TAG, "No accelerometer") }
        running = true
        val periodUs = ACCEL_PERIOD_US.coerceAtLeast(accel.minDelay.toLong()).toInt()
        val latencyUs = if (accel.fifoMaxEventCount > 0) {
            minOf(ACCEL_BATCH_LATENCY_US, accel.maxDelay.toLong()).toInt()
        } else {
            0
        }
        sensorManager.registerListener(this, accel, periodUs, latencyUs)
        Log.i(
            TAG,
            "Accelerometer registered: ${periodUs / 1000} ms period, batch ${latencyUs / 1000} ms, " +
                "fifo=${accel.fifoMaxEventCount} events, wakeUp=${accel.isWakeUpSensor}",
        )

        if (heartSensor != null) {
            handler.post(heartCycle)
            Log.i(TAG, "Heart rate: ${HEART_WINDOW_MS / 1000}s window every ${HEART_PERIOD_MS / 1000}s")
        } else {
            Log.w(TAG, "No heart-rate sensor")
        }
        return true
    }

    fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        unregisterHeart()
        sensorManager.unregisterListener(this)
    }

    private fun registerHeart() {
        val sensor = heartSensor ?: return
        if (heartRegistered) return
        heartRegistered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        Log.d(TAG, "Heart-rate window opened: $heartRegistered")
    }

    private fun unregisterHeart() {
        if (!heartRegistered) return
        sensorManager.unregisterListener(this, heartSensor)
        heartRegistered = false
        Log.d(TAG, "Heart-rate window closed")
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

        /** 1 Hz: sixty samples per minute slice is plenty for a movement standard deviation. */
        private const val ACCEL_PERIOD_US = 1_000_000L

        /** Ask the sensor hub to deliver batches once every five minutes. */
        private const val ACCEL_BATCH_LATENCY_US = 5 * 60_000_000L
        const val HEART_WINDOW_MS = 60_000L
        /** One PPG window every 15 minutes: enough for an average, cheap enough for a night. */
        const val HEART_PERIOD_MS = 15 * 60_000L
    }
}

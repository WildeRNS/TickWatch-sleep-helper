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
 * Збір сирих даних з датчиків годинника: акселерометр (рух) і пульсометр (PPG).
 *
 * Акселерометр слухається безперервно з низькою частотою, а оптичний пульсометр — вікнами
 * по [HEART_WINDOW_MS] кожні [HEART_PERIOD_MS]. Безперервний PPG на TicWatch Pro 5 садить
 * батарею за ніч, а для оцінки стадій достатньо одного вікна на 5-хвилинний відрізок.
 *
 * Якщо сенсора пульсу немає (або немає дозволу BODY_SENSORS), рух збирається далі,
 * і детектор працює лише за акселерометром.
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
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        heartSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HEART_RATE)

        val accel = accelSensor ?: return false.also { Log.w(TAG, "Акселерометра немає") }
        running = true
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_NORMAL)
        Log.i(TAG, "Акселерометр зареєстровано")

        if (heartSensor != null) {
            handler.post(heartCycle)
            Log.i(TAG, "Пульсометр: вікно ${HEART_WINDOW_MS / 1000} с кожні ${HEART_PERIOD_MS / 1000} с")
        } else {
            Log.w(TAG, "Сенсора пульсу немає")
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
        Log.d(TAG, "Вікно пульсу відкрите: $heartRegistered")
    }

    private fun unregisterHeart() {
        if (!heartRegistered) return
        sensorManager.unregisterListener(this, heartSensor)
        heartRegistered = false
        Log.d(TAG, "Вікно пульсу закрите")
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

    private companion object {
        const val TAG = "SensorCollector"
        const val HEART_WINDOW_MS = 60_000L
        const val HEART_PERIOD_MS = 5 * 60_000L
    }
}

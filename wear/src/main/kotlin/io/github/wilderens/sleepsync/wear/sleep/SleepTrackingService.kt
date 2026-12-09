package io.github.wilderens.sleepsync.wear.sleep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import io.github.wilderens.sleepsync.shared.ScheduleWindow
import io.github.wilderens.sleepsync.wear.MainActivity
import io.github.wilderens.sleepsync.wear.R
import io.github.wilderens.sleepsync.wear.TrackingState
import io.github.wilderens.sleepsync.wear.dnd.DndController
import io.github.wilderens.sleepsync.wear.schedule.ChargingState
import io.github.wilderens.sleepsync.wear.schedule.SleepScheduleStore
import io.github.wilderens.sleepsync.wear.schedule.SleepScheduler
import io.github.wilderens.sleepsync.wear.sync.PendingQueue
import io.github.wilderens.sleepsync.wear.sync.SleepSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Foreground-сервіс, який тримає збір сенсорів протягом ночі.
 *
 * Wear OS не дає слухати акселерометр/пульсометр у фоні без foreground-сервісу,
 * тому сервіс показує постійне сповіщення та тримає частковий wake lock.
 *
 * Сервіс не працює, поки годинник на зарядці: старт у такому стані відхиляється,
 * а якщо поставити годинник на зарядку посеред ночі — сесія завершується й зберігається.
 */
class SleepTrackingService : LifecycleService() {

    private var detector: SleepDetector? = null
    private var collector: SensorCollector? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionStartedAt = 0L
    private var motionCount = 0
    private var pulseCount = 0
    private var powerReceiverRegistered = false

    /**
     * Скоуп, не прив'язаний до життєвого циклу сервісу.
     *
     * Зупинка трекінгу має встигнути зберегти сесію і надіслати її на телефон, тому
     * `stopSelf()` викликається лише після завершення цієї роботи (див. [stopTracking]).
     */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Страховка на випадок пропущеної події живлення: раз на хвилину перевіряємо,
     * чи годинник не поставили на зарядку, і завершуємо сесію.
     */
    private val chargeGuard = object : Runnable {
        override fun run() {
            if (!TrackingState.running.value) return
            if (ChargingState.isCharging(this@SleepTrackingService)) {
                TrackingState.charging.value = true
                Log.i(TAG, "Годинник на зарядці — завершую сесію (періодична перевірка)")
                stopTracking(reason = "Годинник на зарядці — запис зупинено")
            } else {
                mainHandler.postDelayed(this, CHARGE_CHECK_MS)
            }
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    if (TrackingState.running.value) {
                        Log.i(TAG, "Годинник на зарядці — завершую сесію")
                        stopTracking(reason = "Годинник на зарядці — запис зупинено")
                    }
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    Log.i(TAG, "Знято з зарядки — перевіряю розклад")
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
            ACTION_FLUSH -> flushQueue()
            else -> {
                // Перезапуск системою без інтенту: відновлюємось лише якщо зараз вікно сну.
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
        attachForeground()

        if (ChargingState.isCharging(this)) {
            TrackingState.charging.value = true
            TrackingState.status.value = "Годинник на зарядці — трекінг не запущено"
            Log.i(TAG, "Відмова від старту: годинник на зарядці")
            shutdown()
            return
        }
        TrackingState.charging.value = false

        val newDetector = SleepDetector()
        detector = newDetector
        motionCount = 0
        pulseCount = 0
        sessionStartedAt = System.currentTimeMillis()

        val newCollector = SensorCollector(
            context = this,
            onMotion = { ts, magnitude ->
                newDetector.addMotion(ts, magnitude)
                motionCount++
                if (motionCount % 300 == 0) TrackingState.motionSamples.value = motionCount
            },
            onPulse = { ts, bpm ->
                newDetector.addPulse(ts, bpm)
                pulseCount++
                TrackingState.pulseSamples.value = pulseCount
                Log.d(TAG, "Пульс: $bpm")
            },
        )
        collector = newCollector
        val started = newCollector.start()

        acquireWakeLock()
        registerPowerReceiver()
        applyDndPolicy()

        TrackingState.running.value = true
        TrackingState.startedAtMs.value = sessionStartedAt
        mainHandler.removeCallbacks(chargeGuard)
        mainHandler.postDelayed(chargeGuard, CHARGE_CHECK_MS)
        TrackingState.status.value = when {
            !started -> "Немає акселерометра"
            !newCollector.hasHeartRate -> "Працює без пульсометра"
            auto -> "Автозапис сну"
            else -> "Запис сну"
        }
        Log.i(TAG, "Трекінг стартував (auto=$auto), акселерометр=$started, пульс=${newCollector.hasHeartRate}")
    }

    private fun applyDndPolicy() {
        val schedule = SleepScheduleStore(this).load()
        val dnd = DndController(this)
        TrackingState.dndActive.value = if (schedule.dndWhileSleeping) {
            dnd.enable()
        } else {
            if (dnd.isApplied()) dnd.restore()
            false
        }
        Log.i(TAG, "DND під час сну: ${TrackingState.dndActive.value}")
    }

    private fun stopTracking(reason: String? = null) {
        val activeDetector = detector
        val wasRunning = TrackingState.running.value
        mainHandler.removeCallbacks(chargeGuard)
        collector?.stop()
        collector = null
        releaseWakeLock()
        unregisterPowerReceiver()
        DndController(this).restore()
        TrackingState.dndActive.value = false
        TrackingState.running.value = false
        TrackingState.startedAtMs.value = null

        detector = null
        if (activeDetector != null && wasRunning) {
            val startedAt = sessionStartedAt
            workScope.launch {
                try {
                    finishSession(activeDetector, startedAt, System.currentTimeMillis(), reason)
                } catch (t: Throwable) {
                    Log.e(TAG, "Не вдалося завершити сесію", t)
                } finally {
                    shutdown()
                }
            }
        } else {
            TrackingState.status.value = reason ?: "Зупинено"
            shutdown()
        }
    }

    private suspend fun finishSession(detector: SleepDetector, startMs: Long, endMs: Long, reason: String?) {
        if (endMs - startMs < MIN_SESSION_MS) {
            TrackingState.status.value = reason?.let { "$it. Сесія занадто коротка" }
                ?: "Занадто коротка сесія, не збережено"
            SleepScheduler(this).applyCurrentState()
            return
        }
        val session = detector.buildSession(UUID.randomUUID().toString(), startMs, endMs)
        Log.i(
            TAG,
            "Сесія ${session.sessionId}: рух=${detector.motionCount()}, пульс=${detector.pulseCount()}, " +
                "сегментів=${session.segments.size}",
        )
        val queue = PendingQueue(this)
        queue.add(session)
        TrackingState.pendingSessions.value = queue.size()
        TrackingState.status.value = "Надсилаю на телефон"
        val delivered = SleepSender(this).send(session)
        if (delivered) {
            val remaining = queue.all().filterNot { it.sessionId == session.sessionId }
            queue.replace(remaining)
            TrackingState.lastSyncMs.value = System.currentTimeMillis()
            TrackingState.status.value = "Надіслано"
        } else {
            TrackingState.status.value = "Чекає на телефон"
        }
        TrackingState.pendingSessions.value = queue.size()
        SleepScheduler(this).applyCurrentState()
    }

    /** Повторна спроба доставити все, що накопичилось у черзі (виклик з UI). */
    private fun flushQueue() {
        workScope.launch {
            val queue = PendingQueue(this@SleepTrackingService)
            val sender = SleepSender(this@SleepTrackingService)
            val pending = queue.all()
            if (pending.isEmpty()) {
                TrackingState.status.value = "Черга порожня"
                return@launch
            }
            val left = pending.filterNot { sender.send(it) }
            queue.replace(left)
            TrackingState.pendingSessions.value = left.size
            TrackingState.status.value = if (left.isEmpty()) "Чергу відправлено" else "Частина в черзі"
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
        .setContentTitle("Запис сну")
        .setContentText("Сенсори годинника активні")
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
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Трекінг сну",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SleepSync:tracking").apply {
            setReferenceCounted(false)
            acquire(MAX_SESSION_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /** Гасить foreground-режим і сам сервіс — викликається лише після збереження й відправки. */
    private fun shutdown() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val activeDetector = detector
        if (activeDetector != null) {
            val endMs = System.currentTimeMillis()
            if (endMs - sessionStartedAt >= MIN_SESSION_MS) {
                val snapshot = activeDetector.buildSession(UUID.randomUUID().toString(), sessionStartedAt, endMs)
                PendingQueue(this).add(snapshot)
                TrackingState.pendingSessions.value = PendingQueue(this).size()
                Log.i(TAG, "onDestroy: збережено часткову сесію ${snapshot.sessionId}")
            }
        }
        mainHandler.removeCallbacks(chargeGuard)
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
        const val ACTION_START = "io.github.wilderens.sleepsync.wear.START"
        const val ACTION_STOP = "io.github.wilderens.sleepsync.wear.STOP"
        const val ACTION_FLUSH = "io.github.wilderens.sleepsync.wear.FLUSH"
        const val EXTRA_AUTO = "auto"

        private const val CHANNEL_ID = "sleep_tracking"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "SleepTrackingService"
        private const val MIN_SESSION_MS = 10 * 60_000L
        private const val MAX_SESSION_MS = 12 * 60 * 60_000L
        private const val CHARGE_CHECK_MS = 60_000L

        /** Ручний старт з UI. */
        fun start(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AUTO, false)
            context.startForegroundService(intent)
        }

        /**
         * Автоматичний старт за розкладом.
         *
         * Викликається з ресивера будильника: спрацювання точного будильника дає
         * виняток із заборони піднімати foreground-сервіс з фону.
         */
        fun startAuto(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AUTO, true)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.e("SleepTrackingService", "Не вдалося стартувати автотрекінг", it) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        /** Зупинка за розкладом або через зарядку; безпечна, навіть якщо сервіс не запущений. */
        fun stopAuto(context: Context) {
            if (!TrackingState.running.value) return
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
                .onFailure { Log.e("SleepTrackingService", "Не вдалося зупинити трекінг", it) }
        }

        /** Повторити доставку накопичених сесій. */
        fun flush(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_FLUSH)
            context.startService(intent)
        }
    }
}

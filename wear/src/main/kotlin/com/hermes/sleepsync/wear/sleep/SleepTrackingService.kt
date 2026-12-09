package com.hermes.sleepsync.wear.sleep

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.hermes.sleepsync.wear.MainActivity
import com.hermes.sleepsync.wear.R
import com.hermes.sleepsync.wear.TrackingState
import com.hermes.sleepsync.wear.sync.PendingQueue
import com.hermes.sleepsync.wear.sync.SleepSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Foreground-сервіс, який тримає збір сенсорів протягом ночі.
 *
 * Wear OS не дає слухати акселерометр/пульсометр у фоні без foreground-сервісу,
 * тому сервіс стартує явно з UI, показує постійне сповіщення та тримає частковий wake lock.
 */
class SleepTrackingService : LifecycleService() {

    private var detector: SleepDetector? = null
    private var collector: SensorCollector? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionStartedAt = 0L
    private var motionCount = 0
    private var pulseCount = 0

    /**
     * Скоуп, не прив'язаний до життєвого циклу сервісу.
     *
     * Зупинка трекінгу має встигнути зберегти сесію і надіслати її на телефон, тому
     * `stopSelf()` викликається лише після завершення цієї роботи (див. [stopTracking]).
     */
    private val workScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
            ACTION_START -> startTracking()
            ACTION_FLUSH -> flushQueue()
            else -> if (TrackingState.running.value) attachForeground()
        }
        return START_STICKY
    }

    private fun startTracking() {
        if (TrackingState.running.value) return
        attachForeground()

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
        TrackingState.running.value = true
        TrackingState.startedAtMs.value = sessionStartedAt
        TrackingState.status.value = when {
            !started -> "Немає акселерометра"
            !newCollector.hasHeartRate -> "Працює без пульсометра"
            else -> "Запис сну"
        }
        Log.i(TAG, "Трекінг стартував, акселерометр=$started, пульс=${newCollector.hasHeartRate}")
    }

    private fun stopTracking() {
        val activeDetector = detector
        val wasRunning = TrackingState.running.value
        collector?.stop()
        collector = null
        releaseWakeLock()
        TrackingState.running.value = false

        detector = null
        TrackingState.startedAtMs.value = null
        TrackingState.running.value = false

        if (activeDetector != null && wasRunning) {
            val startedAt = sessionStartedAt
            workScope.launch {
                try {
                    finishSession(activeDetector, startedAt, System.currentTimeMillis())
                } catch (t: Throwable) {
                    Log.e(TAG, "Не вдалося завершити сесію", t)
                } finally {
                    shutdown()
                }
            }
        } else {
            TrackingState.status.value = "Зупинено"
            shutdown()
        }
    }

    private suspend fun finishSession(detector: SleepDetector, startMs: Long, endMs: Long) {
        if (endMs - startMs < MIN_SESSION_MS) {
            TrackingState.status.value = "Занадто коротка сесія, не збережено"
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
        collector?.stop()
        releaseWakeLock()
        TrackingState.running.value = false
        workScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.hermes.sleepsync.wear.START"
        const val ACTION_STOP = "com.hermes.sleepsync.wear.STOP"
        const val ACTION_FLUSH = "com.hermes.sleepsync.wear.FLUSH"

        private const val CHANNEL_ID = "sleep_tracking"
        private const val NOTIFICATION_ID = 42
        private const val TAG = "SleepTrackingService"
        private const val MIN_SESSION_MS = 10 * 60_000L
        private const val MAX_SESSION_MS = 12 * 60 * 60_000L

        fun start(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        /** Повторити доставку накопичених сесій. */
        fun flush(context: Context) {
            val intent = Intent(context, SleepTrackingService::class.java).setAction(ACTION_FLUSH)
            context.startService(intent)
        }
    }
}

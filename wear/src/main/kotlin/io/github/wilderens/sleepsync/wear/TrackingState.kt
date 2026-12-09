package io.github.wilderens.sleepsync.wear

import io.github.wilderens.sleepsync.shared.SleepSchedule
import kotlinx.coroutines.flow.MutableStateFlow

/** Стан трекінгу й налаштувань, який ділять сервіс і UI (один процес на годиннику). */
object TrackingState {
    val running = MutableStateFlow(false)
    val startedAtMs = MutableStateFlow<Long?>(null)
    val motionSamples = MutableStateFlow(0)
    val pulseSamples = MutableStateFlow(0)
    val status = MutableStateFlow("Готово до запуску")
    val lastSyncMs = MutableStateFlow<Long?>(null)
    val pendingSessions = MutableStateFlow(0)

    /** Дзеркало розкладу для UI; джерело істини — [io.github.wilderens.sleepsync.wear.schedule.SleepScheduleStore]. */
    val schedule = MutableStateFlow(SleepSchedule())
    val charging = MutableStateFlow(false)
    val nextRunMs = MutableStateFlow<Long?>(null)
    val dndActive = MutableStateFlow(false)
}

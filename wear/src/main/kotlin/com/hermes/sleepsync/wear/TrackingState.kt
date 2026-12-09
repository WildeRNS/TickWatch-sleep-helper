package com.hermes.sleepsync.wear

import kotlinx.coroutines.flow.MutableStateFlow

/** Стан трекінгу, який ділять сервіс і UI (один процес на годиннику). */
object TrackingState {
    val running = MutableStateFlow(false)
    val startedAtMs = MutableStateFlow<Long?>(null)
    val motionSamples = MutableStateFlow(0)
    val pulseSamples = MutableStateFlow(0)
    val status = MutableStateFlow("Готово до запуску")
    val lastSyncMs = MutableStateFlow<Long?>(null)
    val pendingSessions = MutableStateFlow(0)
}

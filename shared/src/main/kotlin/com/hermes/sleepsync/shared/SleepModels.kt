package com.hermes.sleepsync.shared

import kotlinx.serialization.Serializable

/** Шлях Data Layer для передачі сесій сну з годинника на телефон. */
const val SLEEP_SESSION_PATH = "/sleep/session"

@Serializable
enum class SleepStage { AWAKE, LIGHT, DEEP, REM }

@Serializable
data class HeartRateSample(val timestampUtcMs: Long, val bpm: Int)

@Serializable
data class SleepStageSegment(
    val stage: SleepStage,
    val startUtcMs: Long,
    val endUtcMs: Long,
) {
    val durationMs: Long get() = endUtcMs - startUtcMs
}

@Serializable
data class SleepSession(
    val sessionId: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val segments: List<SleepStageSegment> = emptyList(),
    val heartRate: List<HeartRateSample> = emptyList(),
    val movementScore: Float = 0f,
    val source: String = "wear",
) {
    val durationMs: Long get() = endUtcMs - startUtcMs

    val timeInStageMs: Map<SleepStage, Long>
        get() = segments.groupBy { it.stage }.mapValues { (_, v) -> v.sumOf { it.durationMs } }

    val avgHeartRate: Int?
        get() = heartRate.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.toInt()
}

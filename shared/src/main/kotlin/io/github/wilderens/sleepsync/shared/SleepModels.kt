package io.github.wilderens.sleepsync.shared

import kotlinx.serialization.Serializable

/** Шлях Data Layer для передачі сесій сну з годинника на телефон. */
const val SLEEP_SESSION_PATH = "/sleep/session"

/** Телефон -> годинник: застосувати новий розклад автотрекінгу. */
const val SLEEP_SCHEDULE_SET_PATH = "/sleep/schedule/set"

/** Телефон -> годинник: попросити актуальний розклад. */
const val SLEEP_SCHEDULE_REQUEST_PATH = "/sleep/schedule/request"

/** Годинник -> телефон: актуальний стан розкладу (відповідь на set/request і після локальних змін). */
const val SLEEP_SCHEDULE_STATE_PATH = "/sleep/schedule/state"

/**
 * Розклад автоматичного трекінгу сну.
 *
 * Час зберігається як хвилини від півночі в локальному часі: 21:00 -> 1260, 08:00 -> 480.
 * Вікно може переходити через північ (start > end), це нормальний випадок.
 */
@Serializable
data class SleepSchedule(
    val enabled: Boolean = false,
    val startMinuteOfDay: Int = 21 * 60,
    val endMinuteOfDay: Int = 8 * 60,
    val dndWhileSleeping: Boolean = true,
) {
    val startLabel: String get() = formatMinuteOfDay(startMinuteOfDay)
    val endLabel: String get() = formatMinuteOfDay(endMinuteOfDay)
}

fun formatMinuteOfDay(minuteOfDay: Int): String {
    val normalized = ((minuteOfDay % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY
    return "%02d:%02d".format(normalized / 60, normalized % 60)
}

const val MINUTES_PER_DAY = 24 * 60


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

package io.github.wilderns.sleepsync.shared

import kotlinx.serialization.Serializable

/** Data Layer path carrying sleep sessions from the watch to the phone. */
const val SLEEP_SESSION_PATH = "/sleep/session"

/** Phone -> watch: apply a new auto tracking schedule. */
const val SLEEP_SCHEDULE_SET_PATH = "/sleep/schedule/set"

/** Phone -> watch: ask for the current schedule. */
const val SLEEP_SCHEDULE_REQUEST_PATH = "/sleep/schedule/request"

/** Watch -> phone: current schedule state (reply to set/request and after local changes). */
const val SLEEP_SCHEDULE_STATE_PATH = "/sleep/schedule/state"

/** Watch -> phone: live tracking state, sent on every start, stop and asleep/awake transition. */
const val SLEEP_STATE_PATH = "/sleep/state"

/**
 * What the watch is doing right now.
 *
 * Sent the moment detection changes rather than with the finished session, so the phone can show
 * "sleeping since 21:14" while the night is still going on.
 */
@Serializable
data class LiveSleepState(
    val sessionRunning: Boolean,
    val asleep: Boolean,
    val sessionStartedUtcMs: Long? = null,
    val asleepSinceUtcMs: Long? = null,
    val updatedAtUtcMs: Long,
    /** Watch charge level as the watch reported it; null when the source cannot provide one. */
    val batteryPercent: Int? = null,
    /** True while the watch sits on the charger; tracking is blocked in that state. */
    val charging: Boolean = false,
    /** Confirmed wake-ups so far in the current session; the night is not split by them. */
    val wakeCount: Int = 0,
)

/**
 * Automatic sleep tracking schedule.
 *
 * Time is stored as minutes from midnight in local time: 21:00 -> 1260, 08:00 -> 480.
 * The window may cross midnight (start > end), which is a normal case.
 */
@Serializable
data class SleepSchedule(
    /** Track sleep automatically inside the window. */
    val enabled: Boolean = false,
    val startMinuteOfDay: Int = 21 * 60,
    val endMinuteOfDay: Int = 8 * 60,
    /** Turn on Do not disturb when sleep is actually detected (not at the scheduled start). */
    val dndWhileSleeping: Boolean = true,
    /** Switch the watch to vibrate mode inside its own window, regardless of sleep detection. */
    val silentModeEnabled: Boolean = false,
    val silentStartMinuteOfDay: Int = 21 * 60,
    val silentEndMinuteOfDay: Int = 9 * 60,
) {
    val startLabel: String get() = formatMinuteOfDay(startMinuteOfDay)
    val endLabel: String get() = formatMinuteOfDay(endMinuteOfDay)
    val silentStartLabel: String get() = formatMinuteOfDay(silentStartMinuteOfDay)
    val silentEndLabel: String get() = formatMinuteOfDay(silentEndMinuteOfDay)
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

/**
 * A stretch of confirmed being awake inside one night.
 *
 * A night is one session even when the wearer wakes up for a few minutes: those stretches are kept
 * here so the fact of a wake-up is recorded without splitting the night into several sessions.
 */
@Serializable
data class AwakeSpan(val startUtcMs: Long, val endUtcMs: Long) {
    val durationMs: Long get() = (endUtcMs - startUtcMs).coerceAtLeast(0)
}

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
    /** Kept for sessions recorded by older builds that stored stages; new sessions leave it empty. */
    val segments: List<SleepStageSegment> = emptyList(),
    val heartRate: List<HeartRateSample> = emptyList(),
    val movementScore: Float = 0f,
    val source: String = "wear",
    /** First moment sleep was detected inside the tracking window (null if never detected). */
    val asleepStartUtcMs: Long? = null,
    /** Last moment sleep was still detected. */
    val asleepEndUtcMs: Long? = null,
    /** Total detected sleep time inside the window; 0 when sleep was never confirmed. */
    val asleepMs: Long = 0,
    /**
     * Confirmed awake time inside this session. A brief wake-up leaves [asleepMs] evidence and does
     * not start a new session, so the night stays one card with "woke up 3 times" on it.
     */
    val awakeMs: Long = 0,
    /** Number of confirmed wake-ups inside the session. */
    val wakeCount: Int = 0,
    /** Where each of those wake-ups happened. */
    val awakeSpans: List<AwakeSpan> = emptyList(),
    /**
     * Moment the wearer finally got out of bed, when steps confirmed the rise during the last awake
     * stretch. Null when no rise was detected (manual stop, older builds).
     */
    val gotUpUtcMs: Long? = null,
) {
    val durationMs: Long get() = endUtcMs - startUtcMs

    /** True for sessions recorded before sleep detection was introduced. */
    val hasStages: Boolean get() = segments.isNotEmpty()

    /** True for sessions recorded before a night could contain wake-ups. */
    val hasWakes: Boolean get() = wakeCount > 0 || awakeSpans.isNotEmpty()


    val timeInStageMs: Map<SleepStage, Long>
        get() = segments.groupBy { it.stage }.mapValues { (_, v) -> v.sumOf { it.durationMs } }

    val avgHeartRate: Int?
        get() = heartRate.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.toInt()
}

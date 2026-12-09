package io.github.wilderens.sleepsync.wear.sleep

import io.github.wilderens.sleepsync.shared.HeartRateSample
import io.github.wilderens.sleepsync.shared.SleepSession
import io.github.wilderens.sleepsync.shared.SleepStage
import io.github.wilderens.sleepsync.shared.SleepStageSegment
import kotlin.math.abs
import kotlin.math.sqrt

/** One accelerometer sample: timestamp and acceleration magnitude in m/s². */
data class MotionSample(val timestampMs: Long, val magnitude: Float)

/** One heart-rate sample. */
data class PulseSample(val timestampMs: Long, val bpm: Int)

/** Result of one 5-minute sleep epoch. */
data class Epoch(
    val startMs: Long,
    val endMs: Long,
    val stage: SleepStage,
    val avgBpm: Int?,
    val movementStd: Float,
)

/**
 * Heuristic sleep detector driven by accelerometer and heart-rate data.
 *
 * The logic is deliberately kept away from the Android API: this is plain Kotlin covered by unit
 * tests. Per-epoch rules:
 *  - high movement -> AWAKE;
 *  - very low movement and heart rate clearly below baseline -> DEEP;
 *  - low movement and elevated heart-rate variability -> REM;
 *  - everything else -> LIGHT.
 *
 * This is not a medical device: stages are estimates and accuracy depends on how the watch sits on
 * the wrist.
 */
class SleepDetector(
    private val epochMs: Long = DEFAULT_EPOCH_MS,
) {
    private val motion = ArrayList<MotionSample>(64 * 1024)
    private val pulses = ArrayList<PulseSample>(1024)

    fun addMotion(timestampMs: Long, magnitude: Float) {
        if (magnitude.isFinite()) motion += MotionSample(timestampMs, magnitude)
    }

    fun addPulse(timestampMs: Long, bpm: Int) {
        if (bpm in 25..220) pulses += PulseSample(timestampMs, bpm)
    }

    fun motionCount(): Int = motion.size

    fun pulseCount(): Int = pulses.size

    fun clear() {
        motion.clear()
        pulses.clear()
    }

    fun buildSession(sessionId: String, startMs: Long, endMs: Long): SleepSession {
        val epochs = buildEpochs(startMs, endMs)
        val segments = mergeStages(epochs)
        val movementScore = if (epochs.isEmpty()) 0f else epochs.map { it.movementStd }.average().toFloat()
        return SleepSession(
            sessionId = sessionId,
            startUtcMs = startMs,
            endUtcMs = endMs,
            segments = segments,
            heartRate = pulses.map { HeartRateSample(it.timestampMs, it.bpm) },
            movementScore = movementScore,
            source = "wear:sensors",
        )
    }

    private fun buildEpochs(startMs: Long, endMs: Long): List<Epoch> {
        if (endMs <= startMs) return emptyList()
        val baseline = baselineBpm() ?: 0.0
        val result = ArrayList<Epoch>()
        var cursor = startMs
        var previous: SleepStage? = null
        while (cursor < endMs) {
            val until = minOf(cursor + epochMs, endMs)
            val epochMotion = motion.filter { it.timestampMs in cursor until until }
            val epochPulse = pulses.filter { it.timestampMs in cursor until until }
            val movementStd = stdOf(epochMotion.map { it.magnitude })
            val avgBpm = epochPulse.takeIf { it.isNotEmpty() }?.map { it.bpm }?.average()?.toInt()
            val hrStd = stdOf(epochPulse.map { it.bpm.toFloat() })
            val stage = classify(
                hasMotionData = epochMotion.isNotEmpty(),
                movementStd = movementStd,
                avgBpm = avgBpm,
                hrStd = hrStd,
                baselineBpm = baseline,
                previous = previous,
            )
            result += Epoch(cursor, until, stage, avgBpm, movementStd)
            previous = stage
            cursor = until
        }
        return result
    }

    private fun classify(
        hasMotionData: Boolean,
        movementStd: Float,
        avgBpm: Int?,
        hrStd: Float,
        baselineBpm: Double,
        previous: SleepStage?,
    ): SleepStage {
        if (!hasMotionData) return previous ?: SleepStage.LIGHT
        if (movementStd >= AWAKE_MOTION_STD) return SleepStage.AWAKE
        if (avgBpm == null || baselineBpm <= 0.0) {
            return if (movementStd < DEEP_MOTION_STD) SleepStage.DEEP else SleepStage.LIGHT
        }
        val relaxedPulse = avgBpm <= baselineBpm - DEEP_HR_DROP_BPM
        return when {
            movementStd < DEEP_MOTION_STD && relaxedPulse -> SleepStage.DEEP
            movementStd < DEEP_MOTION_STD && hrStd >= REM_PULSE_STD -> SleepStage.REM
            movementStd < AWAKE_MOTION_STD / 2 -> SleepStage.LIGHT
            else -> SleepStage.AWAKE
        }
    }

    private fun mergeStages(epochs: List<Epoch>): List<SleepStageSegment> {
        if (epochs.isEmpty()) return emptyList()
        val out = ArrayList<SleepStageSegment>()
        var currentStage = epochs.first().stage
        var segmentStart = epochs.first().startMs
        var lastEnd = epochs.first().endMs
        for (epoch in epochs.drop(1)) {
            if (epoch.stage == currentStage) {
                lastEnd = epoch.endMs
            } else {
                out += SleepStageSegment(currentStage, segmentStart, lastEnd)
                currentStage = epoch.stage
                segmentStart = epoch.startMs
                lastEnd = epoch.endMs
            }
        }
        out += SleepStageSegment(currentStage, segmentStart, lastEnd)
        return out
    }

    /**
     * Session baseline heart rate — the median of all samples.
     *
     * Deep sleep is defined as a marked drop (by [DEEP_HR_DROP_BPM]) against this median, so the
     * baseline has to reflect typical nightly heart rate, not its minimum.
     */
    private fun baselineBpm(): Double? {
        if (pulses.size < 5) return null
        val sorted = pulses.map { it.bpm }.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) {
            (sorted[mid - 1] + sorted[mid]) / 2.0
        } else {
            sorted[mid].toDouble()
        }
    }

    private fun stdOf(values: List<Float>): Float {
        if (values.size < 2) return 0f
        val mean = values.average()
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        return sqrt(abs(variance)).toFloat()
    }

    companion object {
        const val DEFAULT_EPOCH_MS = 5 * 60_000L
        const val AWAKE_MOTION_STD = 0.30f
        const val DEEP_MOTION_STD = 0.10f

        /** How far heart rate has to fall below the session median for deep sleep. */
        const val DEEP_HR_DROP_BPM = 5.0
        const val REM_PULSE_STD = 4.0f
    }
}

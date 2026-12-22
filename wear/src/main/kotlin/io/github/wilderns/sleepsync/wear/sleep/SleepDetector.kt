package io.github.wilderns.sleepsync.wear.sleep

import io.github.wilderns.sleepsync.shared.AwakeSpan
import io.github.wilderns.sleepsync.shared.SleepSession
import kotlin.math.abs
import kotlin.math.sqrt

/** One accelerometer sample: timestamp and acceleration magnitude in m/s². */
data class MotionSample(val timestampMs: Long, val magnitude: Float)

/** One closed slice of time; [movementStd] decides whether the slice looks like sleep. */
data class Epoch(
    val startMs: Long,
    val endMs: Long,
    val movementStd: Float,
    val sampleCount: Int,
    val maxDeviation: Float = 0f,
) {
    val durationMs: Long get() = endMs - startMs
}

/**
 * Answers one question only: is the wearer asleep right now?
 *
 * Stages are deliberately not modelled — the app reports the fact and the duration of sleep, which
 * is what wrist accelerometer data can honestly support.
 *
 * Rules, applied once per closed [epochMs] slice:
 *  - a slice counts as restless when movement is above [AWAKE_MOTION_STD];
 *  - [QUIET_TO_SLEEP_MS] of continuous quiet slices means sleep has started, and the reported onset
 *    is the beginning of that quiet stretch (not the moment the threshold was crossed);
 *  - [RESTLESS_TO_WAKE_MS] of continuous restless slices ends it; shorter stirrings do not, so a
 *    change of position does not split the night;
 *  - a hardware motion trigger is a hint, not a verdict: [WAKE_TRIGGERS_TO_CONFIRM] triggers within
 *    [WAKE_TRIGGER_WINDOW_MS] (or [VENDOR_AWAKE_TO_WAKE_MS] of the firmware's own awake code) end it,
 *    a single stir does not — one turning-over at 22:03 once ended a whole night;
 *  - a slice without samples (doze, sensor hiccup) counts as quiet: an unmoving watch is not
 *    evidence of being awake.
 *
 * Plain Kotlin with no Android dependency, covered by unit tests.
 */
class SleepDetector(
    private val epochMs: Long = DEFAULT_EPOCH_MS,
) {
    private val motionSamples = ArrayList<MotionSample>(64 * 1024)
    private val epochs = ArrayList<Epoch>()

    private var appliedEpochs = 0
    private var originMs = -1L
    private var epochIndex = -1L
    private var sampleSum = 0.0
    private var sampleSqSum = 0.0
    private var sampleCount = 0

    /** Epochs explicitly marked as restless by an external motion trigger. */
    private val forcedRestless = HashSet<Long>()

    private var maxDeviation = 0f
    private var quietRunMs = 0L
    private var quietRunStartMs: Long? = null
    private var restlessRunMs = 0L
    private var restlessRunStartMs: Long? = null

    /** Timestamps of motion triggers that arrived while sleep was confirmed. */
    private val wakeTriggers = ArrayDeque<Long>()

    /** When the firmware first reported its own "awake" code, cleared as soon as it stops saying so. */
    private var vendorAwakeSinceMs: Long? = null

    /** Sticky firmware verdict: the sensor reports on change, so it stays awake until it says otherwise. */
    private var vendorAwake = false

    /** Hardware step events inside [RISE_BURST_WINDOW_MS], one timestamp per step. */
    private val stepTimes = ArrayDeque<Long>()

    /** Last proof of being active: a step, a screen in use or a motion trigger. */
    private var lastActivityMs = 0L

    /** Quiet time before this moment cannot confirm sleep: the wearer just moved or used a screen. */
    private var awakeEvidenceUntilMs = 0L

    /** First step of the [STEPS_TO_RISE] burst that looked like getting out of bed. */
    private var riseBurstStartMs: Long? = null

    /** When the wearer was confirmed out of bed after the last wake-up; null when never detected. */
    var gotUpAtMs: Long? = null
        private set

    /** Current verdict: true once sleep is confirmed, false once waking is confirmed. */
    var asleep: Boolean = false
        private set

    /** Beginning of the quiet stretch that was confirmed as sleep. */
    var asleepSinceMs: Long? = null
        private set

    /** Last moment sleep was still confirmed. */
    var asleepUntilMs: Long? = null
        private set

    /** Total confirmed sleep time, excluding the restless stretch that ended it. */
    var asleepTotalMs: Long = 0
        private set

    /**
     * First confirmed sleep onset of the night. Later wake-ups do not move it: the reported night
     * starts where sleep actually began, not where the last stretch of it began.
     */
    var firstAsleepSinceMs: Long? = null
        private set

    /** Start of the awake stretch in progress, null while asleep. */
    var awakeSinceMs: Long? = null
        private set

    /** Confirmed wake-ups inside the night. A wake-up is recorded, it does not end the night. */
    var wakeCount: Int = 0
        private set

    /** Every closed awake stretch, in order. The open one is reported by [awakeTotalMs]. */
    private val awakeSpans = ArrayList<AwakeSpan>()

    /** Awake time so far, including the stretch still in progress at [nowMs]. */
    fun awakeTotalMs(nowMs: Long): Long {
        val closed = awakeSpans.sumOf { it.durationMs }
        val open = awakeSinceMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        return closed + open
    }

    /**
     * Anchors the timeline at the session start, so [poll] can advance the clock before the first
     * motion sample arrives. Without this anchor a still watch produces no samples at all and the
     * detector could never confirm sleep — which is exactly the case the trigger-based collector
     * creates by design.
     */
    fun begin(timestampMs: Long) {
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
    }

    fun addMotion(timestampMs: Long, magnitude: Float) {
        if (!magnitude.isFinite()) return
        motionSamples += MotionSample(timestampMs, magnitude)
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
        advanceTo((timestampMs - originMs) / epochMs)
        sampleSum += magnitude
        sampleSqSum += magnitude.toDouble() * magnitude
        sampleCount++
        val deviation = abs(magnitude - GRAVITY)
        if (deviation > maxDeviation) maxDeviation = deviation
    }

    /**
     * Records a movement event that did not come from a streamed sample — the significant-motion
     * trigger used to keep the accelerometer off. Marks the slice containing [timestampMs] as
     * restless and closes it, so the verdict updates without waiting for more samples.
     */
    fun markRestless(timestampMs: Long) {
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
        advanceTo((timestampMs - originMs) / epochMs)
        forcedRestless += epochStart(epochIndex)
        closeCurrentEpoch(force = true)
        epochIndex += 1
    }

    /**
     * Records a hardware motion trigger — the significant-motion event the collector uses to keep the
     * accelerometer off — and decides whether it ends the night.
     *
     * A trigger is a hint, not a verdict. One turning-over at 22:03 while falling asleep ended a whole
     * night in real use, while a genuine morning wake-up on the same watch produced two triggers six
     * minutes apart (07:04 and 07:11). So sleep ends only when [WAKE_TRIGGERS_TO_CONFIRM] triggers land
     * within [WAKE_TRIGGER_WINDOW_MS]; anything less is just a restless slice.
     */
    fun triggerMotion(timestampMs: Long) {
        markRestless(timestampMs)
        // A stir counts as activity for a rise already in progress, but not as awake evidence: a
        // turning-over in bed must not delay sleep confirmation by three more minutes.
        if (timestampMs > lastActivityMs) lastActivityMs = timestampMs
        if (!asleep) {
            evaluateGotUp(timestampMs)
            return
        }
        wakeTriggers.addLast(timestampMs)
        while (wakeTriggers.size > 1 && timestampMs - wakeTriggers.first() > WAKE_TRIGGER_WINDOW_MS) {
            wakeTriggers.removeFirst()
        }
        if (wakeTriggers.size >= WAKE_TRIGGERS_TO_CONFIRM) confirmWake(timestampMs)
    }

    /**
     * Hardware pedometer events. A still wrist can be an awake person lying in bed; a walk cannot.
     *  - while asleep, [STEPS_TO_WAKE] steps within [STEP_WAKE_WINDOW_MS] confirm the wake-up at once
     *    (no waiting for a second motion trigger or three restless minutes);
     *  - [STEPS_TO_RISE] steps within [RISE_BURST_WINDOW_MS] mark the start of getting out of bed,
     *    which [poll] promotes to [gotUpAtMs] once the wearer has stayed up for [RISE_MIN_AWAKE_MS];
     *  - steps are also awake evidence: quiet minutes after them do not confirm sleep again.
     */
    fun noteSteps(count: Int, timestampMs: Long) {
        if (count <= 0) return
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
        repeat(count.coerceAtMost(MAX_STEPS_PER_EVENT)) { stepTimes.addLast(timestampMs) }
        trimSteps(timestampMs)
        noteActivity(timestampMs)
        if (asleep) {
            val wakeWindow = stepTimes.filter { timestampMs - it <= STEP_WAKE_WINDOW_MS }
            if (wakeWindow.size >= STEPS_TO_WAKE) confirmWake(timestampMs)
        }
        if (!asleep && awakeSinceMs != null && riseBurstStartMs == null) {
            val burst = stepTimes.filter { timestampMs - it <= RISE_BURST_WINDOW_MS }
            if (burst.size >= STEPS_TO_RISE) riseBurstStartMs = burst.first()
        }
        evaluateGotUp(timestampMs)
    }

    /**
     * The phone or the watch screen was switched on: the wearer is interacting with it, so the
     * stillness that follows is not falling asleep. Activity after a wake-up also keeps a rise
     * candidate alive (a breakfast where the phone is in hand).
     */
    fun noteScreenActivity(timestampMs: Long) {
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
        noteActivity(timestampMs)
        evaluateGotUp(timestampMs)
    }

    private fun noteActivity(timestampMs: Long) {
        if (timestampMs > lastActivityMs) lastActivityMs = timestampMs
        val hold = timestampMs + AWAKE_EVIDENCE_HOLD_MS
        if (hold > awakeEvidenceUntilMs) awakeEvidenceUntilMs = hold
    }

    private fun trimSteps(nowMs: Long) {
        while (stepTimes.isNotEmpty() && nowMs - stepTimes.first() > RISE_BURST_WINDOW_MS) {
            stepTimes.removeFirst()
        }
    }

    /**
     * Promotes a step burst to a confirmed rise when the wearer has stayed up long enough for the
     * night to be over and is still active. Returning to bed resets [riseBurstStartMs] at the next
     * confirmed sleep, so a night-time toilet trip never ends the night.
     */
    private fun evaluateGotUp(nowMs: Long) {
        if (asleep || gotUpAtMs != null) return
        val awakeSince = awakeSinceMs ?: return
        val burstStart = riseBurstStartMs ?: return
        if (nowMs - awakeSince < RISE_MIN_AWAKE_MS) return
        if (nowMs - lastActivityMs > RISE_ACTIVITY_GAP_MS) return
        gotUpAtMs = maxOf(burstStart, awakeSince)
    }

    /**
     * Feeds the firmware's own sleep-sensor verdict in: `true` for its awake code, `false` for
     * anything else. Sleep ends when that verdict holds for [VENDOR_AWAKE_TO_WAKE_MS], which [poll]
     * evaluates as time passes — the sensor only speaks on change, so the check cannot happen here.
     */
    fun noteVendorState(awake: Boolean, timestampMs: Long) {
        if (!awake) {
            vendorAwake = false
            vendorAwakeSinceMs = null
            return
        }
        vendorAwake = true
        if (vendorAwakeSinceMs == null) vendorAwakeSinceMs = timestampMs
    }

    /**
     * Ends a confirmed sleep at [timestampMs], keeping the sleep time accumulated so far.
     *
     * This does not end the night: the timestamp is remembered as the start of an awake stretch, and
     * a later quiet stretch puts the wearer back to sleep inside the same session.
     */
    private fun confirmWake(timestampMs: Long) {
        if (!asleep) return
        asleep = false
        asleepUntilMs = timestampMs
        awakeSinceMs = timestampMs
        wakeCount += 1
        restlessRunMs = 0
        restlessRunStartMs = null
        // The quiet run belongs to the stretch that just ended. Left running, the next quiet epoch
        // re-confirms sleep at once from a start that long precedes the wake-up: the night of 15→16
        // Dec was stored as 16.4 h asleep in a 10-hour session, with awake spans ending before they
        // began, because the firmware-awake path does not pass the restless branch above.
        quietRunMs = 0
        quietRunStartMs = null
        wakeTriggers.clear()
        // The firmware verdict is sticky on purpose: the sensor speaks only on change, so a still
        // wrist after this wake-up must not confirm sleep while it still reports "awake".
    }

    /**
     * The firmware verdict is sticky, because its sensor reports on change, but not forever: if it
     * said "awake" at 07:42 and never sends another state, it must not block the sleep of the next
     * night. After [VENDOR_AWAKE_HOLD_MS] the old verdict is ignored until the sensor speaks again.
     */
    private fun vendorAwakeAt(timestampMs: Long): Boolean {
        if (!vendorAwake) return false
        val since = vendorAwakeSinceMs ?: return false
        return timestampMs - since <= VENDOR_AWAKE_HOLD_MS
    }

    /**
     * Closes slices that received no samples, so a watch that stops reporting still advances time.
     * Call it from a periodic tick (the tracking service does this once a minute).
     */
    fun poll(nowMs: Long) {
        if (originMs < 0) return
        advanceTo((nowMs - originMs) / epochMs)
        val awakeSince = vendorAwakeSinceMs
        if (asleep) {
            if (awakeSince != null && vendorAwakeAt(nowMs) && nowMs - awakeSince >= VENDOR_AWAKE_TO_WAKE_MS) {
                confirmWake(nowMs)
            }
            return
        }
        evaluateGotUp(nowMs)
    }

    fun motionCount(): Int = motionSamples.size

    /** Slices the detector has judged, sampled or not — the useful number for diagnostics. */
    fun epochCount(): Int = appliedEpochs

    fun clear() {
        motionSamples.clear()
        epochs.clear()
        originMs = -1L
        epochIndex = -1L
        sampleSum = 0.0
        sampleSqSum = 0.0
        sampleCount = 0
        appliedEpochs = 0
        quietRunMs = 0
        quietRunStartMs = null
        restlessRunMs = 0
        restlessRunStartMs = null
        forcedRestless.clear()
        maxDeviation = 0f
        asleep = false
        asleepSinceMs = null
        asleepUntilMs = null
        asleepTotalMs = 0
        firstAsleepSinceMs = null
        awakeSinceMs = null
        wakeCount = 0
        awakeSpans.clear()
        wakeTriggers.clear()
        vendorAwake = false
        vendorAwakeSinceMs = null
        stepTimes.clear()
        lastActivityMs = 0L
        awakeEvidenceUntilMs = 0L
        riseBurstStartMs = null
        gotUpAtMs = null
    }

    fun buildSession(sessionId: String, startMs: Long, endMs: Long): SleepSession {
        val measured = epochs.filter { it.sampleCount > 0 }
        val movementScore = if (measured.isEmpty()) 0f else measured.map { it.movementStd }.average().toFloat()
        // A night in progress can be finished while the wearer is awake: the open stretch is closed
        // at the session end so "awake, but the night is not over" is measured, not lost.
        val spans = awakeSpans
            .map { AwakeSpan(it.startUtcMs.coerceIn(startMs, endMs), it.endUtcMs.coerceIn(startMs, endMs)) }
            .filter { it.endUtcMs > it.startUtcMs }
            .toMutableList()
        awakeSinceMs?.let { if (endMs > it) spans += AwakeSpan(it.coerceAtLeast(startMs), endMs) }
        val durationMs = (endMs - startMs).coerceAtLeast(0L)
        val awakeMs = spans.sumOf { it.durationMs }
        val asleepStart = (firstAsleepSinceMs ?: asleepSinceMs)?.coerceIn(startMs, endMs)
        val asleepEnd = asleepUntilMs?.coerceIn(startMs, endMs)
        val asleepSpan = if (asleepStart != null && asleepEnd != null) (asleepEnd - asleepStart).coerceAtLeast(0L) else 0L
        // Sleep total is accumulated per whole slice, while the onset and the wake-up are exact
        // moments inside slices: without this clamp a wake-up in the middle of a slice left more
        // sleep than the span between onset and wake-up, and asleep + awake longer than the session.
        val asleepMs = asleepTotalMs
            .coerceAtMost(asleepSpan)
            .coerceAtMost((durationMs - awakeMs).coerceAtLeast(0L))
            .coerceAtLeast(0L)
        return SleepSession(
            sessionId = sessionId,
            startUtcMs = startMs,
            endUtcMs = endMs,
            segments = emptyList(),
            movementScore = movementScore,
            source = "wear:detector",
            asleepStartUtcMs = asleepStart,
            asleepEndUtcMs = asleepEnd,
            asleepMs = asleepMs,
            awakeMs = awakeMs,
            wakeCount = wakeCount,
            awakeSpans = spans,
            gotUpUtcMs = gotUpAtMs?.coerceIn(startMs, endMs),
        )
    }

    /**
     * Closes the running slice and every empty slice before [targetIndex] (bounded).
     *
     * Empty slices are recorded as quiet: a watch that reports nothing is not evidence of being
     * awake, and the trigger-based collector produces exactly that. Skipping them (as an earlier
     * version did) meant a still watch never advanced the clock at all.
     */
    private fun advanceTo(targetIndex: Long) {
        if (targetIndex <= epochIndex) return
        if (!closeCurrentEpoch()) {
            // A slice nobody sampled is quiet, not missing: record it before moving on, otherwise a
            // still watch (the trigger-based collector emits nothing) would never accumulate time.
            applyEpoch(Epoch(epochStart(epochIndex), epochStart(epochIndex + 1), 0f, 0))
        }
        epochIndex += 1
        val lastIndex = minOf(targetIndex, epochIndex + MAX_EMPTY_EPOCHS)
        while (epochIndex < lastIndex) {
            applyEpoch(Epoch(epochStart(epochIndex), epochStart(epochIndex + 1), 0f, 0))
            epochIndex++
        }
    }

    private fun closeCurrentEpoch(force: Boolean = false): Boolean {
        if (sampleCount == 0 && !force) return false
        val mean: Double = if (sampleCount == 0) GRAVITY.toDouble() else sampleSum / sampleCount
        val variance = if (sampleCount == 0) 0.0 else (sampleSqSum / sampleCount) - mean * mean
        val std = sqrt(abs(variance)).toFloat()
        val epoch = Epoch(
            startMs = epochStart(epochIndex),
            endMs = epochStart(epochIndex + 1),
            movementStd = std,
            sampleCount = sampleCount,
            maxDeviation = maxDeviation,
        )
        epochs += epoch
        applyEpoch(epoch)
        sampleSum = 0.0
        sampleSqSum = 0.0
        sampleCount = 0
        maxDeviation = 0f
        return true
    }

    private fun applyEpoch(epoch: Epoch) {
        appliedEpochs++
        val restless = forcedRestless.remove(epoch.startMs) ||
            (epoch.sampleCount > 0 &&
                (epoch.movementStd >= AWAKE_MOTION_STD || epoch.maxDeviation >= AWAKE_DEVIATION))
        if (restless) {
            quietRunMs = 0
            quietRunStartMs = null
            if (restlessRunStartMs == null) restlessRunStartMs = epoch.startMs
            restlessRunMs += epoch.durationMs
            if (asleep) asleepTotalMs += epoch.durationMs
            if (asleep && restlessRunMs >= RESTLESS_TO_WAKE_MS) {
                val wakeAt = restlessRunStartMs ?: epoch.startMs
                val restlessSoFar = restlessRunMs
                confirmWake(wakeAt)
                // The restless stretch that confirmed the wake-up is not sleep, and it is counted as
                // awake time by [awakeTotalMs] from the same timestamp.
                asleepTotalMs = (asleepTotalMs - restlessSoFar).coerceAtLeast(0)
            }
            return
        }
        restlessRunMs = 0
        restlessRunStartMs = null
        if (!asleep && (vendorAwakeAt(epoch.endMs) || epoch.endMs <= awakeEvidenceUntilMs)) {
            // Steps, a screen in use or the firmware's own awake verdict: stillness right after them
            // is an awake person lying still, not sleep. Drop the quiet run instead of letting ten
            // such minutes confirm sleep again at 07:18 (which is how the 22 Dec night stayed asleep
            // until DND had to be cleared by the end of the session).
            quietRunMs = 0
            quietRunStartMs = null
            return
        }
        if (quietRunStartMs == null) quietRunStartMs = epoch.startMs
        quietRunMs += epoch.durationMs
        var countedThisEpoch = false
        if (!asleep && quietRunMs >= QUIET_TO_SLEEP_MS) {
            val quietStart = quietRunStartMs ?: epoch.startMs
            asleep = true
            val awakeFrom = awakeSinceMs
            // Backdating sleep to the start of the quiet stretch is honest for falling asleep the
            // first time, and for a re-sleep that began well after a confirmed wake-up. It is not
            // when the quiet run began at (or before) the very moment sleep was declared over: the
            // wearer was reported awake for the whole quiet stretch, and moving the onset back
            // would close a zero-length awake span (dropped), erase that awake time and store the
            // night as continuous sleep. The night of 19->20 Dec did exactly that: wakeCount 2 with
            // one span, asleepMs longer than asleepEnd - asleepStart. There sleep starts only now,
            // the awake stretch runs up to this confirming slice, and the slice itself is awake.
            if (awakeFrom != null && quietStart <= awakeFrom) {
                asleepSinceMs = epoch.endMs
                asleepUntilMs = epoch.endMs
                if (epoch.endMs > awakeFrom) awakeSpans += AwakeSpan(awakeFrom, epoch.endMs)
            } else {
                asleepSinceMs = quietStart
                // The quiet stretch that confirmed sleep is sleep as well, and the reported onset is
                // its start: counting only from the confirming epoch would lose ten minutes at every
                // re-sleep. The awake stretch closes where the quiet run began, so the reported
                // wake-up is only as long as it lasted.
                asleepTotalMs += quietRunMs - epoch.durationMs
                if (awakeFrom != null) {
                    val awakeUntil = quietStart.coerceAtLeast(awakeFrom)
                    if (awakeUntil > awakeFrom) awakeSpans += AwakeSpan(awakeFrom, awakeUntil)
                }
                countedThisEpoch = true
            }
            awakeSinceMs = null
            if (firstAsleepSinceMs == null) firstAsleepSinceMs = asleepSinceMs
            // A new sleep starts with a clean slate: triggers, vendor codes and the quiet run of the
            // previous stretch must not count towards ending this one.
            quietRunMs = 0
            quietRunStartMs = null
            wakeTriggers.clear()
            riseBurstStartMs = null
            gotUpAtMs = null
            // vendorAwakeSinceMs / vendorAwake stay: the firmware verdict is sticky until the sensor
            // reports another state, and it must keep blocking sleep while it says "awake".
        } else if (asleep) {
            countedThisEpoch = true
        }
        if (countedThisEpoch) {
            asleepTotalMs += epoch.durationMs
            asleepUntilMs = epoch.endMs
        }
    }

    private fun epochStart(index: Long): Long = originMs + index * epochMs

    companion object {
        /** Upper bound on empty slices filled in one go, so a long gap cannot spin the loop. */
        private const val MAX_EMPTY_EPOCHS = 24L * 60

        const val DEFAULT_EPOCH_MS = 60_000L

        /** Movement (standard deviation of acceleration) that marks a slice as restless. */
        const val AWAKE_MOTION_STD = 0.30f

        /** A single sample this far from gravity is movement too — one jolt is not a "still" slice. */
        const val AWAKE_DEVIATION = 0.50f

        /** Standard gravity, used as the baseline when a slice has no samples. */
        const val GRAVITY = 9.81f

        /** Continuous quiet time that confirms sleep has started. */
        const val QUIET_TO_SLEEP_MS = 10 * 60_000L

        /** Continuous restless time that confirms the person is awake again. */
        const val RESTLESS_TO_WAKE_MS = 3 * 60_000L

        /** Motion triggers that confirm a wake-up, counted within [WAKE_TRIGGER_WINDOW_MS]. */
        const val WAKE_TRIGGERS_TO_CONFIRM = 2

        /** How far apart two triggers may be and still describe one wake-up. */
        const val WAKE_TRIGGER_WINDOW_MS = 15 * 60_000L

        /** How long the firmware's awake code must hold before it ends the night. */
        const val VENDOR_AWAKE_TO_WAKE_MS = 10 * 60_000L

        /** How long a sticky firmware "awake" verdict is trusted when the sensor stays silent. */
        const val VENDOR_AWAKE_HOLD_MS = 2 * 60 * 60_000L

        /** Steps inside this window while asleep confirm the wake-up immediately. */
        const val STEP_WAKE_WINDOW_MS = 3 * 60_000L

        /** A still wrist cannot produce this many steps: the wearer is walking, so they are awake. */
        const val STEPS_TO_WAKE = 12

        /** Steps inside this window after a wake-up look like getting out of bed, not turning over. */
        const val RISE_BURST_WINDOW_MS = 5 * 60_000L
        const val STEPS_TO_RISE = 25

        /**
         * How long the wearer must stay up, still active, before the rise is recorded as getting
         * up. Ten minutes and not five: a 3 a.m. bathroom trip can produce a 25-step burst and be
         * awake for five minutes before going back to bed; a rising wearer is still walking or
         * using a screen ten minutes later, and a bathroom trip has gone quiet and is asleep again
         * by then (three minutes of hold + ten quiet minutes).
         */
        const val RISE_MIN_AWAKE_MS = 10 * 60_000L

        /** A step, motion or screen in use this recently means the rise is still going on. */
        const val RISE_ACTIVITY_GAP_MS = 4 * 60_000L

        /** Quiet time after a step, motion or screen in use cannot confirm sleep. */
        const val AWAKE_EVIDENCE_HOLD_MS = 3 * 60_000L

        /** Upper bound for a single counter delta (defends against a sensor replay). */
        const val MAX_STEPS_PER_EVENT = 64
    }
}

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

/** One confirmed sleep stretch; [endMs] is null while sleep is still confirmed. */
private data class SleepBlock(val startMs: Long, var endMs: Long? = null)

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
    /** Event sink for the persistent night trace; tests leave it as a no-op. */
    private val onEvent: (String) -> Unit = {},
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

    /**
     * Latest report from the phone. While its screen is on the wearer is using the phone — the
     * 22→23 Dec night had the app confirm sleep at 23:08 while the phone was actively in use until
     * 23:29, because phone screen reports only fed the DND gate and never the detector.
     */
    private var phoneScreenOn = false
    private var phoneScreenAtMs = 0L

    /** When the current uninterrupted phone-screen-on stretch began; null while the screen is off. */
    private var phoneScreenOnSinceMs: Long? = null

    /** First phone screen use after the current wake-up; a phone in hand proves a morning rise. */
    private var phoneUseSinceAwakeMs: Long? = null

    /** Closed sleep stretches of the night; [SleepBlock.endMs] stays null while sleep is confirmed. */
    private val sleepBlocks = ArrayList<SleepBlock>()

    /** Every confirmed wake-up timestamp, used to count only the wakes after the main onset. */
    private val wakeTimes = ArrayList<Long>()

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
    fun awakeTotalMs(nowMs: Long): Long =
        awakeSpans.sumOf { it.durationMs } + currentAwakeMs(nowMs)

    /** Length of the awake stretch in progress at [nowMs]; zero while asleep. */
    fun currentAwakeMs(nowMs: Long): Long =
        awakeSinceMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L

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
        if (wakeTriggers.size >= WAKE_TRIGGERS_TO_CONFIRM) confirmWake(timestampMs, "motion triggers")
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
            if (wakeWindow.size >= STEPS_TO_WAKE) confirmWake(timestampMs, "steps")
        }
        if (!asleep && awakeSinceMs != null && riseBurstStartMs == null) {
            val burst = stepTimes.filter { timestampMs - it <= RISE_BURST_WINDOW_MS }
            if (burst.size >= STEPS_TO_RISE) {
                riseBurstStartMs = burst.first()
                onEvent("rise burst start=${riseBurstStartMs} at=$timestampMs")
            }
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

    /**
     * The phone screen changed state. A screen that stays on is continuous awake evidence: the
     * phone reports heartbeat states every five minutes, and with [PHONE_SCREEN_STALE_MS] the state
     * also survives a missed heartbeat, so quiet can never accumulate while the wearer is typing.
     * A screen off only holds quiet back for the normal [AWAKE_EVIDENCE_HOLD_MS] — putting the
     * phone down is not falling asleep yet, but it is the usual start of trying to.
     */
    fun notePhoneScreen(screenOn: Boolean, timestampMs: Long) {
        if (originMs < 0) {
            originMs = timestampMs
            epochIndex = 0
        }
        val wasOn = phoneScreenOn
        val wasOnSince = phoneScreenOnSinceMs
        if (screenOn) {
            if (!wasOn || wasOnSince == null) phoneScreenOnSinceMs = timestampMs
        } else {
            phoneScreenOnSinceMs = null
        }
        phoneScreenOn = screenOn
        phoneScreenAtMs = timestampMs
        onEvent("phone screen ${if (screenOn) "on" else "off"} at=$timestampMs")
        if (asleep) {
            val heldOnMs = if (!screenOn && wasOn && wasOnSince != null) timestampMs - wasOnSince else 0L
            when {
                screenOn && phoneScreenHeldLongEnough(timestampMs) -> {
                    endSleepForLongPhoneScreen(timestampMs)
                }
                !screenOn && heldOnMs >= PHONE_SCREEN_WAKE_MS -> {
                    endSleepForPhoneScreen(timestampMs, heldOnMs)
                }
            }
            if (!asleep) evaluateGotUp(timestampMs)
            return
        }
        if (screenOn) {
            if (awakeSinceMs != null) phoneUseSinceAwakeMs = timestampMs
            // Anything quiet accumulated while the screen is already in use is not sleep.
            quietRunMs = 0
            quietRunStartMs = null
        }
        // A repeated "screen off" is a heartbeat, not new activity: the phone repeats its state on
        // every watch heartbeat. Treating each one as activity restarted the three-minute hold on
        // 30→31 Dec at 22:48, 22:51, 22:56, 23:01, 23:05 and 23:19, so the onset moved from the
        // real 22:50 to 23:30. Only a state change may hold the quiet run back.
        if (screenOn || wasOn) noteActivity(timestampMs)
        evaluateGotUp(timestampMs)
    }

    /** The phone screen has been on (and reporting) long enough to be real use, not a glow. */
    private fun phoneScreenHeldLongEnough(timestampMs: Long): Boolean {
        if (!phoneScreenOn) return false
        if (timestampMs - phoneScreenAtMs > PHONE_SCREEN_STALE_MS) return false
        val since = phoneScreenOnSinceMs ?: return false
        return timestampMs - since >= PHONE_SCREEN_WAKE_MS
    }

    private fun endSleepForLongPhoneScreen(timestampMs: Long): Boolean {
        if (!asleep || !phoneScreenHeldLongEnough(timestampMs)) return false
        val heldMs = timestampMs - (phoneScreenOnSinceMs ?: timestampMs)
        endSleepForPhoneScreen(timestampMs, heldMs)
        return true
    }

    /**
     * A long phone screen while asleep ends the current block. It is a real wake when the session
     * already has a main night block: this block is >= 60 min, or an earlier block was. A later
     * short block after the night (28 Dec: 05:44-06:52 after 02:11-04:48) is sleep, not a false
     * onset; invalidating it left awakeSince null and blocked gotUp until the window end. Only an
     * early short block with no main block behind it is a false onset.
     */
    private fun endSleepForPhoneScreen(timestampMs: Long, heldMs: Long) {
        if (hasRealNightBlock(timestampMs)) {
            onEvent("phone screen stayed on ${heldMs / 1000}s while asleep; confirming wake")
            confirmWake(timestampMs, "phone screen use")
        } else {
            onEvent("phone screen stayed on ${heldMs / 1000}s while asleep; invalidating false block")
            invalidateSleepForPhoneUse(timestampMs)
        }
        noteActivity(timestampMs)
    }

    private fun hasRealNightBlock(timestampMs: Long): Boolean =
        currentSleepIsMain(timestampMs) || sleepBlocks.dropLast(1).any { block ->
            val end = block.endMs ?: return@any false
            end - block.startMs >= MAIN_SLEEP_MIN_MS
        }

    /** Whether the current sleep block is already a real night (>= 60 min), not an early false onset. */
    private fun currentSleepIsMain(timestampMs: Long): Boolean {
        val last = sleepBlocks.lastOrNull()
        val start = if (last != null && last.endMs == null) last.startMs else asleepSinceMs ?: return false
        return timestampMs - start >= MAIN_SLEEP_MIN_MS
    }

    /**
     * A phone screen held on while the wrist is still means the "sleep" block was false: the wearer
     * was using the phone. Drop the verdict without recording a wake-up, so an early false block
     * (22:35-22:47 on 24 Dec) cannot become the night's onset or promote a fake morning rise.
     */
    private fun invalidateSleepForPhoneUse(timestampMs: Long) {
        if (!asleep) return
        asleep = false
        asleepUntilMs = timestampMs
        sleepBlocks.lastOrNull()?.let { if (it.endMs == null) it.endMs = timestampMs }
        onEvent("sleep invalidated at=$timestampMs by phone screen use")
        quietRunMs = 0
        quietRunStartMs = null
        restlessRunMs = 0
        restlessRunStartMs = null
        wakeTriggers.clear()
        phoneUseSinceAwakeMs = null
    }

    private fun phoneScreenActiveAt(timestampMs: Long): Boolean =
        phoneScreenOn && timestampMs >= phoneScreenAtMs &&
            timestampMs - phoneScreenAtMs <= PHONE_SCREEN_STALE_MS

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
        if (nowMs - awakeSince < RISE_MIN_AWAKE_MS) return
        val burstStart = riseBurstStartMs
        if (burstStart != null && nowMs - lastActivityMs <= RISE_ACTIVITY_GAP_MS) {
            gotUpAtMs = maxOf(burstStart, awakeSince)
            onEvent("got up at=$gotUpAtMs via steps burst")
            return
        }
        // Phone in hand after waking: no step burst is needed to know the wearer is up. A brief
        // toilet trip never stays awake for RISE_MIN_AWAKE_MS, so it cannot promote this.
        val phoneAt = phoneUseSinceAwakeMs ?: return
        if (phoneAt >= awakeSince) {
            gotUpAtMs = phoneAt
            onEvent("got up at=$gotUpAtMs via phone use (awake since $awakeSince)")
        }
    }

    /**
     * Records the rise when the session ends while the wearer is already confirmed awake.
     *
     * The regular rise requires ten awake minutes; a morning whose wake is confirmed only a few
     * minutes before the sleep window closes otherwise loses gotUp altogether (25→26 Dec: wake
     * 07:14:40, window end 07:20:12). The first phone use after the wake is the best timestamp;
     * without one the confirmed wake itself is used.
     */
    fun finalizeGotUpAtSessionEnd(nowMs: Long) {
        if (asleep || gotUpAtMs != null) return
        val awakeSince = awakeSinceMs ?: return
        val phoneAt = phoneUseSinceAwakeMs?.takeIf { it in awakeSince..nowMs }
        gotUpAtMs = phoneAt ?: awakeSince
        onEvent("got up at=$gotUpAtMs at session end (awake since $awakeSince)")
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
    private fun confirmWake(timestampMs: Long, reason: String) {
        if (!asleep) return
        asleep = false
        asleepUntilMs = timestampMs
        awakeSinceMs = timestampMs
        wakeCount += 1
        wakeTimes += timestampMs
        sleepBlocks.lastOrNull()?.let { if (it.endMs == null) it.endMs = timestampMs }
        onEvent("wake confirmed at=$timestampMs reason=$reason")
        restlessRunMs = 0
        restlessRunStartMs = null
        phoneUseSinceAwakeMs = null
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
            if (endSleepForLongPhoneScreen(nowMs)) return
            if (awakeSince != null && vendorAwakeAt(nowMs) && nowMs - awakeSince >= VENDOR_AWAKE_TO_WAKE_MS) {
                confirmWake(nowMs, "vendor awake 10 min")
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
        phoneScreenOn = false
        phoneScreenAtMs = 0L
        phoneScreenOnSinceMs = null
        phoneUseSinceAwakeMs = null
        sleepBlocks.clear()
        wakeTimes.clear()
        riseBurstStartMs = null
        gotUpAtMs = null
    }

    fun buildSession(sessionId: String, startMs: Long, endMs: Long): SleepSession {
        val measured = epochs.filter { it.sampleCount > 0 }
        val movementScore = if (measured.isEmpty()) 0f else measured.map { it.movementStd }.average().toFloat()
        val durationMs = (endMs - startMs).coerceAtLeast(0L)
        // The night is the first substantial sleep block, not every quiet stretch that happened to
        // last ten minutes. The 22→23 Dec night opened with a 34-minute still block at 22:13 that
        // was followed by 56 minutes awake with the phone in hand; treating it as the onset made
        // every summary start 1.5 hours before the wearer actually fell asleep. The final 7.5-hour
        // block is the night, so the earlier one is awake-in-bed time, not sleep.
        val blocks = sleepBlocks.mapNotNull { block ->
            val rawEnd = block.endMs ?: asleepUntilMs ?: return@mapNotNull null
            val from = block.startMs.coerceIn(startMs, endMs)
            val to = rawEnd.coerceIn(startMs, endMs)
            if (to > from) from to to else null
        }
        val mainIndex = if (blocks.isEmpty()) {
            -1
        } else {
            // The first block that can be a night is the night. If the whole recording was shorter
            // than MAIN_SLEEP_MIN_MS (a nap or a test), the first block stays the night.
            blocks.indexOfFirst { it.second - it.first >= MAIN_SLEEP_MIN_MS }.let { if (it >= 0) it else 0 }
        }
        val mainStart = if (mainIndex >= 0) blocks[mainIndex].first else null

        // A night in progress can be finished while the wearer is awake: the open stretch is closed
        // at the session end so "awake, but the night is not over" is measured, not lost.
        val rawSpans = awakeSpans
            .map { AwakeSpan(it.startUtcMs.coerceIn(startMs, endMs), it.endUtcMs.coerceIn(startMs, endMs)) }
            .filter { it.endUtcMs > it.startUtcMs }
            .toMutableList()
        awakeSinceMs?.let { if (endMs > it) rawSpans += AwakeSpan(it.coerceAtLeast(startMs), endMs) }
        val spans: List<AwakeSpan> = if (mainStart == null) {
            rawSpans
        } else {
            val list = ArrayList<AwakeSpan>()
            // The first block was not the night: everything from that false onset to the real one
            // is awake time (the phone was in hand in between), so it replaces the smaller awake
            // stretches recorded inside it. A main first block adds nothing: going to sleep at the
            // start of the tracker is latency, not a wake-up, and must not inflate awake time.
            if (mainIndex > 0) {
                val falseOnset = blocks.first().first
                if (mainStart > falseOnset) list += AwakeSpan(falseOnset, mainStart)
            }
            rawSpans.forEach { span ->
                val from = maxOf(span.startUtcMs, mainStart)
                if (span.endUtcMs > from) list += AwakeSpan(from, span.endUtcMs)
            }
            list
        }
        val awakeMs = spans.sumOf { it.durationMs }
        val asleepStart = mainStart?.coerceIn(startMs, endMs)
        val asleepEnd = if (mainIndex >= 0) blocks.last().second.coerceIn(startMs, endMs) else null
        val asleepSpan = if (asleepStart != null && asleepEnd != null) {
            (asleepEnd - asleepStart).coerceAtLeast(0L)
        } else {
            0L
        }
        // Never more sleep than the asleep span, and asleep + awake must fit in the session.
        val blockSleep = if (mainIndex >= 0) blocks.drop(mainIndex).sumOf { it.second - it.first } else asleepTotalMs
        val asleepMs = blockSleep
            .coerceAtMost(asleepSpan)
            .coerceAtMost((durationMs - awakeMs).coerceAtLeast(0L))
            .coerceAtLeast(0L)
        val wakes = if (mainStart != null) wakeTimes.count { it >= mainStart } else wakeCount
        val gotUp = gotUpAtMs?.takeIf { mainStart == null || it >= mainStart }?.coerceIn(startMs, endMs)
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
            wakeCount = wakes,
            awakeSpans = spans,
            gotUpUtcMs = gotUp,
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
        onEvent(
            "epoch t=${epoch.startMs} n=${epoch.sampleCount} std=${(epoch.movementStd * 1000).toInt() / 1000.0} " +
                "restless=$restless asleepBefore=$asleep quietBefore=${quietRunMs / 1000}s",
        )
        if (asleep && endSleepForLongPhoneScreen(epoch.endMs)) return
        if (restless) {
            quietRunMs = 0
            quietRunStartMs = null
            if (restlessRunStartMs == null) restlessRunStartMs = epoch.startMs
            restlessRunMs += epoch.durationMs
            if (asleep) asleepTotalMs += epoch.durationMs
            if (asleep && restlessRunMs >= RESTLESS_TO_WAKE_MS) {
                val wakeAt = restlessRunStartMs ?: epoch.startMs
                val restlessSoFar = restlessRunMs
                confirmWake(wakeAt, "restless 3 min")
                // The restless stretch that confirmed the wake-up is not sleep, and it is counted as
                // awake time by [awakeTotalMs] from the same timestamp.
                asleepTotalMs = (asleepTotalMs - restlessSoFar).coerceAtLeast(0)
            }
            return
        }
        restlessRunMs = 0
        restlessRunStartMs = null
        if (!asleep &&
            (vendorAwakeAt(epoch.endMs) || epoch.endMs <= awakeEvidenceUntilMs ||
                phoneScreenActiveAt(epoch.endMs))
        ) {
            // Steps, a screen in use or the firmware's own awake verdict: stillness right after them
            // is an awake person lying still, not sleep. Drop the quiet run instead of letting ten
            // such minutes confirm sleep again at 07:18 (which is how the 22 Dec night stayed asleep
            // until DND had to be cleared by the end of the session). A phone screen that is on
            // blocks quiet for as long as it keeps reporting (heartbeats every five minutes).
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
            if (awakeFrom != null && quietStart <= awakeFrom) {
                // The quiet stretch began at (or before) the very moment sleep was declared over:
                // the wearer was reported awake for the whole stretch, and moving the onset back
                // would close a zero-length awake span (dropped), erase that awake time and store
                // the night as continuous sleep (19->20 Dec). Sleep starts only now.
                asleepSinceMs = epoch.endMs
                asleepUntilMs = epoch.endMs
                if (epoch.endMs > awakeFrom) awakeSpans += AwakeSpan(awakeFrom, epoch.endMs)
            } else {
                // The ten quiet minutes are a confirmation window, not proof that sleep began when
                // they began: lying in bed awake and still counts. Backdating the onset by the whole
                // window put 22:05 on a night whose phone was in use until 23:29; only a two-minute
                // margin before the confirmation is kept, never before the quiet run itself.
                val onset = maxOf(quietStart, epoch.endMs - ONSET_BACKDATE_MS)
                asleepSinceMs = onset
                asleepUntilMs = epoch.endMs
                // Count the (short) stretch between that onset and the confirmation; the following
                // slices are counted whole.
                asleepTotalMs += (epoch.endMs - onset).coerceAtLeast(0L)
                if (awakeFrom != null) {
                    val awakeUntil = onset.coerceAtLeast(awakeFrom)
                    if (awakeUntil > awakeFrom) awakeSpans += AwakeSpan(awakeFrom, awakeUntil)
                }
            }
            sleepBlocks += SleepBlock(asleepSinceMs ?: epoch.endMs)
            onEvent(
                "sleep confirmed onset=${asleepSinceMs} quietStart=$quietStart " +
                    "confirm=${epoch.endMs} backdate=${epoch.endMs - (asleepSinceMs ?: epoch.endMs)}ms",
            )
            awakeSinceMs = null
            if (firstAsleepSinceMs == null) firstAsleepSinceMs = asleepSinceMs
            // A new sleep starts with a clean slate: triggers, vendor codes and the quiet run of the
            // previous stretch must not count towards ending this one.
            quietRunMs = 0
            quietRunStartMs = null
            wakeTriggers.clear()
            riseBurstStartMs = null
            gotUpAtMs = null
            phoneUseSinceAwakeMs = null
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

        /**
         * How far before the confirming minute the reported onset may lie. The 10-minute quiet run
         * is the confirmation window; treating all of it as sleep put onset up to 10 minutes early
         * and, with the phone ignored, hours before the wearer actually fell asleep.
         */
        const val ONSET_BACKDATE_MS = 2 * 60_000L

        /**
         * A sleep block shorter than this is not the nightly sleep: the 22→23 Dec first block lasted
         * 34 minutes of lying still before a 56-minute awake stretch, and 28→29 Dec opened with a
         * real 84-minute sleep block that the old 90-minute threshold discarded. The first block
         * at least 60 minutes long is the night; shorter early blocks before it are not reported
         * as sleep.
         */
        const val MAIN_SLEEP_MIN_MS = 60 * 60_000L

        /** A phone screen report older than this no longer holds quiet back (two missed heartbeats). */
        private const val PHONE_SCREEN_STALE_MS = 10 * 60_000L

        /** A phone screen held on this long while asleep is real use, not a notification glow. */
        private const val PHONE_SCREEN_WAKE_MS = 60_000L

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

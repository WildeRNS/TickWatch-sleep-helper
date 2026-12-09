package io.github.wilderens.sleepsync.wear.sleep

import io.github.wilderens.sleepsync.shared.SleepStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SleepDetectorTest {

    private val minute = 60_000L

    /** Feeds the detector synthetic data: movement of a given amplitude and noisy heart rate. */
    private fun SleepDetector.feed(
        startMs: Long,
        durationMs: Long,
        noiseAmplitude: Float,
        bpm: Int,
        bpmJitter: Float = 0f,
    ) {
        var ts = startMs
        val step = 200L
        while (ts < startMs + durationMs) {
            addMotion(ts, 9.81f + (Random.nextFloat() - 0.5f) * 2f * noiseAmplitude)
            if (ts % 20_000L < step) addPulse(ts, (bpm + (Random.nextFloat() - 0.5f) * 2f * bpmJitter).toInt())
            ts += step
        }
    }

    @Test
    fun `a calm night produces sleep without wake`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 120 * minute, noiseAmplitude = 0.02f, bpm = 55)

        val session = detector.buildSession("s1", start, start + 120 * minute)

        assertEquals(120 * minute, session.durationMs)
        assertTrue(session.segments.isNotEmpty())
        assertTrue(
            "Expected sleep, got ${session.timeInStageMs}",
            session.timeInStageMs.getOrDefault(SleepStage.AWAKE, 0L) < 10 * minute,
        )
        assertTrue(session.avgHeartRate in 50..60)
    }

    @Test
    fun `an active phase at the start is recognised as wake`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 3.0f, bpm = 75)
        detector.feed(start + 60 * minute, 60 * minute, noiseAmplitude = 0.02f, bpm = 52)

        val session = detector.buildSession("s2", start, start + 120 * minute)
        val awake = session.timeInStageMs.getOrDefault(SleepStage.AWAKE, 0L)
        val asleep = session.timeInStageMs.filterKeys { it != SleepStage.AWAKE }.values.sum()

        assertTrue("Wake should be present: $awake", awake >= 55 * minute)
        assertTrue("Sleep should be present: $asleep", asleep >= 55 * minute)
        assertTrue(
            "The first segment should be AWAKE, not ${session.segments.first().stage}",
            session.segments.first().stage == SleepStage.AWAKE,
        )
    }

    @Test
    fun `low heart rate and silence give deep sleep`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 90 * minute, noiseAmplitude = 0.015f, bpm = 62)
        detector.feed(start + 90 * minute, 60 * minute, noiseAmplitude = 0.005f, bpm = 48)

        val session = detector.buildSession("s3", start, start + 150 * minute)

        assertTrue(
            "Deep sleep not found: ${session.timeInStageMs}",
            session.timeInStageMs.getOrDefault(SleepStage.DEEP, 0L) > 20 * minute,
        )
    }

    @Test
    fun `an empty session does not crash`() {
        val start = 1_700_000_000_000L
        val session = SleepDetector().buildSession("empty", start, start + 30 * minute)
        assertTrue(session.segments.isNotEmpty())
        assertEquals(null, session.avgHeartRate)
    }
}

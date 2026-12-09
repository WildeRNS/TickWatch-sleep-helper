package io.github.wilderens.sleepsync.wear.sleep

import io.github.wilderens.sleepsync.shared.SleepStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SleepDetectorTest {

    private val minute = 60_000L

    /** Годує детектор синтетичними даними: рух заданої амплітуди, пульс із шумом. */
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
    fun `спокійна ніч дає сесію зі сном і без неспання`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 120 * minute, noiseAmplitude = 0.02f, bpm = 55)

        val session = detector.buildSession("s1", start, start + 120 * minute)

        assertEquals(120 * minute, session.durationMs)
        assertTrue(session.segments.isNotEmpty())
        assertTrue(
            "Очікували сон, отримали ${session.timeInStageMs}",
            session.timeInStageMs.getOrDefault(SleepStage.AWAKE, 0L) < 10 * minute,
        )
        assertTrue(session.avgHeartRate in 50..60)
    }

    @Test
    fun `активна фаза на початку розпізнається як неспання`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 3.0f, bpm = 75)
        detector.feed(start + 60 * minute, 60 * minute, noiseAmplitude = 0.02f, bpm = 52)

        val session = detector.buildSession("s2", start, start + 120 * minute)
        val awake = session.timeInStageMs.getOrDefault(SleepStage.AWAKE, 0L)
        val asleep = session.timeInStageMs.filterKeys { it != SleepStage.AWAKE }.values.sum()

        assertTrue("Неспання має бути присутнім: $awake", awake >= 55 * minute)
        assertTrue("Сон має бути присутнім: $asleep", asleep >= 55 * minute)
        assertTrue(
            "Перший сегмент має бути AWAKE, а не ${session.segments.first().stage}",
            session.segments.first().stage == SleepStage.AWAKE,
        )
    }

    @Test
    fun `низький пульс і тиша дають глибокий сон`() {
        val start = 1_700_000_000_000L
        val detector = SleepDetector()
        detector.feed(start, 90 * minute, noiseAmplitude = 0.015f, bpm = 62)
        detector.feed(start + 90 * minute, 60 * minute, noiseAmplitude = 0.005f, bpm = 48)

        val session = detector.buildSession("s3", start, start + 150 * minute)

        assertTrue(
            "Глибокий сон не знайдено: ${session.timeInStageMs}",
            session.timeInStageMs.getOrDefault(SleepStage.DEEP, 0L) > 20 * minute,
        )
    }

    @Test
    fun `порожня сесія не падає`() {
        val start = 1_700_000_000_000L
        val session = SleepDetector().buildSession("empty", start, start + 30 * minute)
        assertTrue(session.segments.isNotEmpty())
        assertEquals(null, session.avgHeartRate)
    }
}

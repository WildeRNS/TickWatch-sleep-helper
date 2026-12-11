package io.github.wilderens.sleepsync.wear.sleep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SleepDetectorTest {

    private val minute = 60_000L
    private val start = 1_700_000_000_000L

    /** Feeds synthetic samples: movement of a given amplitude and noisy heart rate. */
    private fun SleepDetector.feed(
        fromMs: Long,
        durationMs: Long,
        noiseAmplitude: Float,
        bpm: Int = 58,
        bpmJitter: Float = 0f,
    ) {
        var ts = fromMs
        val step = 200L
        while (ts < fromMs + durationMs) {
            addMotion(ts, 9.81f + (Random.nextFloat() - 0.5f) * 2f * noiseAmplitude)
            if (ts % 20_000L < step) {
                addPulse(ts, (bpm + (Random.nextFloat() - 0.5f) * 2f * bpmJitter).toInt())
            }
            ts += step
        }
    }

    @Test
    fun `quiet minutes are confirmed as sleep`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)

        assertTrue("Sleep was not detected", detector.asleep)
        assertEquals("Onset must be the start of the quiet stretch", start, detector.asleepSinceMs)
        assertTrue("Sleep time too short: ${detector.asleepTotalMs}", detector.asleepTotalMs >= 15 * minute)
    }

    @Test
    fun `a silent watch with no samples is confirmed as sleep`() {
        // The trigger-based collector can produce zero accelerometer samples all night: the watch is
        // still, so significant motion never fires. Polls alone must still drive the verdict.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 5 * minute)
        assertFalse("Too early", detector.asleep)

        detector.poll(start + 11 * minute)

        assertTrue("A still watch must be recognised as sleep", detector.asleep)
        val onset = detector.asleepSinceMs
        assertTrue("Onset must be at the session start, was $onset", onset != null && onset <= start + minute)
    }

    @Test
    fun `a motion trigger while asleep ends the night`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        detector.markAwake(start + 400 * minute)

        assertFalse("A significant-motion trigger is a wake-up", detector.asleep)
        // Sleep ends at the wake-up itself, not at the last quiet slice: that is the honest duration.
        assertEquals(start + 400 * minute, detector.asleepUntilMs)
    }

    @Test
    fun `isolated triggers minutes apart end the night`() {
        // Exactly what a real night produced: triggers at 07:04 and 07:11, six minutes apart, never
        // three restless minutes in a row.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 60 * minute)
        assertTrue(detector.asleep)

        detector.markAwake(start + 61 * minute)
        detector.markAwake(start + 67 * minute)

        assertFalse(detector.asleep)
    }

    @Test
    fun `a trigger before sleep is confirmed only marks restlessness`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.markAwake(start + 3 * minute)
        detector.poll(start + 5 * minute)

        assertFalse(detector.asleep)
        detector.poll(start + 14 * minute)
        assertTrue("Ten quiet minutes after the stir confirm sleep", detector.asleep)
    }

    @Test
    fun `polls advance one epoch per minute`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 7 * minute)

        assertEquals("One epoch per elapsed minute", 7, detector.epochCount())
    }

    @Test
    fun `a significant-motion event ends sleep without any samples`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        // One stirring is not waking; three restless minutes in a row are.
        detector.markRestless(start + 31 * minute)
        detector.markRestless(start + 32 * minute)
        detector.markRestless(start + 33 * minute)
        detector.poll(start + 35 * minute)

        assertFalse("Sustained motion must end the confirmed sleep", detector.asleep)
        assertEquals(start + 31 * minute, detector.asleepUntilMs)
    }

    @Test
    fun `sleep is not confirmed before the confirmation window`() {
        val detector = SleepDetector()
        detector.feed(start, 5 * minute, noiseAmplitude = 0.02f)

        assertFalse("Too early to call it sleep", detector.asleep)
        assertEquals(0L, detector.asleepTotalMs)
    }

    @Test
    fun `a short stirring does not end sleep`() {
        val detector = SleepDetector()
        detector.feed(start, 40 * minute, noiseAmplitude = 0.02f)
        detector.feed(start + 40 * minute, 2 * minute, noiseAmplitude = 3.0f)
        detector.feed(start + 42 * minute, 20 * minute, noiseAmplitude = 0.02f)

        assertTrue("Rolling over for two minutes must not count as waking", detector.asleep)
        assertEquals(start, detector.asleepSinceMs)
    }

    @Test
    fun `sustained movement ends sleep and is excluded from sleep time`() {
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 0.02f)
        detector.feed(start + 60 * minute, 20 * minute, noiseAmplitude = 3.0f)

        assertFalse("Sustained movement must wake the detector", detector.asleep)
        assertEquals(start + 60 * minute, detector.asleepUntilMs)
        assertTrue("Awake tail counted as sleep: ${detector.asleepTotalMs}", detector.asleepTotalMs <= 60 * minute)
        assertTrue("Sleep time lost: ${detector.asleepTotalMs}", detector.asleepTotalMs >= 45 * minute)
    }

    @Test
    fun `restless night never becomes sleep`() {
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 3.0f, bpm = 75)

        assertFalse(detector.asleep)
        assertEquals(0L, detector.asleepTotalMs)
        assertNull(detector.asleepSinceMs)
    }

    @Test
    fun `session carries sleep bounds instead of stages`() {
        val detector = SleepDetector()
        detector.feed(start, 90 * minute, noiseAmplitude = 0.02f, bpm = 55)
        // The service polls once a minute, which closes the last slice.
        detector.poll(start + 90 * minute)

        val session = detector.buildSession("s1", start, start + 90 * minute)

        assertTrue("New sessions must not contain stages", session.segments.isEmpty())
        assertFalse(session.hasStages)
        assertEquals(start, session.asleepStartUtcMs)
        assertEquals(start + 90 * minute, session.asleepEndUtcMs)
        assertTrue(session.asleepMs >= 60 * minute)
        assertTrue("Average heart rate: ${session.avgHeartRate}", session.avgHeartRate in 50..60)
    }

    @Test
    fun `an empty session does not crash`() {
        val session = SleepDetector().buildSession("empty", start, start + 30 * minute)

        assertTrue(session.segments.isEmpty())
        assertEquals(0L, session.asleepMs)
        assertNull(session.asleepStartUtcMs)
        assertNull(session.avgHeartRate)
    }

    @Test
    fun `a single motion trigger does not end sleep`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)
        detector.markRestless(start + 30 * minute)

        assertTrue("One movement event must not count as waking", detector.asleep)
    }

    @Test
    fun `motion triggers in three consecutive minutes end sleep`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)
        repeat(3) { minuteIndex -> detector.markRestless(start + (30 + minuteIndex) * minute) }

        assertFalse("Sustained movement events must wake the detector", detector.asleep)
        assertEquals(start + 30 * minute, detector.asleepUntilMs)
    }

    @Test
    fun `motion triggers prevent sleep from being confirmed`() {
        val detector = SleepDetector()
        // Quiet minute, motion event, quiet minute, motion event, ... — never ten quiet minutes in a row.
        repeat(20) { index ->
            detector.feed(start + index * 2 * minute, minute, noiseAmplitude = 0.02f)
            detector.markRestless(start + (index * 2 + 1) * minute)
        }

        assertFalse("Interrupted quiet must not add up to sleep", detector.asleep)
    }

    @Test
    fun `a single strong sample marks the slice restless`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)
        // One jolt inside an otherwise quiet minute: std stays tiny, the deviation must catch it.
        repeat(3) { minuteIndex ->
            detector.addMotion(start + (30 + minuteIndex) * minute, 9.81f + 6f)
            detector.poll(start + (31 + minuteIndex) * minute)
        }

        assertFalse("A jolt per minute for three minutes must wake the detector", detector.asleep)
    }

    @Test
    fun `missing samples keep sleep going instead of waking it up`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)
        // Sensor silence for 20 minutes, then samples again.
        detector.feed(start + 50 * minute, 10 * minute, noiseAmplitude = 0.02f)

        assertTrue("A silent sensor is not evidence of being awake", detector.asleep)
    }
}

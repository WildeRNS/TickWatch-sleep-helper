package io.github.wilderns.sleepsync.wear.sleep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SleepDetectorTest {

    private val minute = 60_000L
    private val start = 1_700_000_000_000L

    /** Feeds synthetic accelerometer samples of a given amplitude. */
    private fun SleepDetector.feed(
        fromMs: Long,
        durationMs: Long,
        noiseAmplitude: Float,
    ) {
        var ts = fromMs
        val step = 200L
        while (ts < fromMs + durationMs) {
            addMotion(ts, 9.81f + (Random.nextFloat() - 0.5f) * 2f * noiseAmplitude)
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
    fun `a single trigger while asleep does not end the night`() {
        // The real failure: one turning-over at 22:03 finished a night that had barely started, and the
        // rest of it went untracked. A trigger alone is a stir.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        detector.triggerMotion(start + 400 * minute)

        assertTrue("One trigger is a stir, not a wake-up", detector.asleep)
    }

    @Test
    fun `two triggers minutes apart end the night`() {
        // Exactly what a real morning produced: triggers at 07:04 and 07:11, six minutes apart, never
        // three restless minutes in a row.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 60 * minute)
        assertTrue(detector.asleep)

        detector.triggerMotion(start + 61 * minute)
        assertTrue("The first of the pair is still only a stir", detector.asleep)
        detector.triggerMotion(start + 67 * minute)

        assertFalse("Two triggers describe one wake-up", detector.asleep)
        // Sleep ends at the confirming trigger, not at the last quiet slice.
        assertEquals(start + 67 * minute, detector.asleepUntilMs)
    }

    @Test
    fun `triggers too far apart do not add up to a wake-up`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 60 * minute)
        assertTrue(detector.asleep)

        detector.triggerMotion(start + 61 * minute)
        detector.triggerMotion(start + 80 * minute)

        assertTrue("Nineteen minutes apart is two separate stirs", detector.asleep)
    }

    @Test
    fun `a short stretch of the vendor awake code does not end the night`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        detector.noteVendorState(awake = true, timestampMs = start + 31 * minute)
        detector.poll(start + 36 * minute)
        assertTrue("Five minutes of the awake code is a blip", detector.asleep)

        detector.noteVendorState(awake = false, timestampMs = start + 36 * minute)
        detector.poll(start + 60 * minute)
        assertTrue("A cleared vendor code must not wake the detector", detector.asleep)
    }

    @Test
    fun `ten minutes of the vendor awake code end the night`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        detector.noteVendorState(awake = true, timestampMs = start + 31 * minute)
        detector.poll(start + 39 * minute)
        assertTrue("Nine minutes is not yet ten", detector.asleep)

        detector.poll(start + 41 * minute)
        assertFalse("Sustained awake from the firmware ends the night", detector.asleep)
    }

    @Test
    fun `a trigger before sleep is confirmed only marks restlessness`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.triggerMotion(start + 3 * minute)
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
        detector.feed(start, 60 * minute, noiseAmplitude = 3.0f)

        assertFalse(detector.asleep)
        assertEquals(0L, detector.asleepTotalMs)
        assertNull(detector.asleepSinceMs)
    }

    @Test
    fun `session carries sleep bounds instead of stages`() {
        val detector = SleepDetector()
        detector.feed(start, 90 * minute, noiseAmplitude = 0.02f)
        // The service polls once a minute, which closes the last slice.
        detector.poll(start + 90 * minute)

        val session = detector.buildSession("s1", start, start + 90 * minute)

        assertTrue("New sessions must not contain stages", session.segments.isEmpty())
        assertFalse(session.hasStages)
        assertEquals(start, session.asleepStartUtcMs)
        assertEquals(start + 90 * minute, session.asleepEndUtcMs)
        assertTrue(session.asleepMs >= 60 * minute)
        // The tracker deliberately records no pulse: no decision depended on it, and the sensor cost
        // power plus a permission whose "foreground" app-op fails silently in the background.
        assertNull("Sessions must not carry a pulse", session.avgHeartRate)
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
    fun `a wake-up is recorded inside one night instead of splitting it`() {
        // The real night: 21:00-21:26, 21:26-22:15, 22:35-00:18, 00:37-07:41 were four sessions for
        // one night's sleep. A wake-up must leave a mark and nothing more.
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 0.02f)
        assertTrue(detector.asleep)

        detector.feed(start + 60 * minute, 7 * minute, noiseAmplitude = 3.0f)
        assertFalse("Sustained movement is still a wake-up", detector.asleep)
        assertEquals(1, detector.wakeCount)

        // Fell asleep again: the night continues, and its onset is still where it began.
        detector.feed(start + 70 * minute, 40 * minute, noiseAmplitude = 0.02f)
        assertTrue("The wearer fell asleep again", detector.asleep)
        assertEquals("The night still starts where it started", start, detector.firstAsleepSinceMs)

        val session = detector.buildSession("night", start, start + 110 * minute)
        assertEquals("One night, one wake-up", 1, session.wakeCount)
        assertEquals(1, session.awakeSpans.size)
        assertTrue("Awake time lost: ${session.awakeMs}", session.awakeMs >= 5 * minute)
        assertEquals("Sleep onset lost", start, session.asleepStartUtcMs)
        assertTrue("Sleep time lost: ${session.asleepMs}", session.asleepMs >= 90 * minute)
    }

    @Test
    fun `a re-sleep confirmed right at the wake-up does not erase the awake stretch`() {
        // The night of 19->20 Dec: the firmware's awake code ended sleep at 01:08:41 and the next
        // slice was already quiet, so the quiet run began at the wake-up itself. Backdating the
        // re-sleep to the start of that run closed a zero-length awake span (dropped) and the night
        // came out as continuous sleep: wakeCount 2 with a single span for the final wake-up only,
        // asleepMs longer than asleepEnd - asleepStart and asleep + awake longer than the session.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        val wokeAt = start + 42 * minute
        detector.noteVendorState(awake = true, timestampMs = start + 30 * minute)
        detector.poll(wokeAt)
        assertFalse("The vendor awake code ends sleep", detector.asleep)
        detector.noteVendorState(awake = false, timestampMs = wokeAt)

        // Twenty-eight quiet minutes after the wake-up: the quiet run began at wokeAt.
        detector.poll(start + 70 * minute)
        assertTrue("Quiet again puts the wearer back to sleep", detector.asleep)
        val onset = detector.asleepSinceMs!!
        assertTrue("Sleep onset $onset is before the confirmed wake-up $wokeAt", onset >= wokeAt)

        detector.poll(start + 90 * minute)
        val end = start + 91 * minute
        val session = detector.buildSession("night", start, end)

        assertEquals("One wake-up was confirmed", 1, session.wakeCount)
        assertEquals("The awake stretch must be kept, not dropped", 1, session.awakeSpans.size)
        assertTrue(
            "The quiet confirmation window was awake: ${session.awakeMs} ms",
            session.awakeMs >= 10 * minute,
        )
        val awakeSpan = session.awakeSpans.first()
        assertEquals("The awake span starts at the wake-up", wokeAt, awakeSpan.startUtcMs)
        assertEquals("The night still starts at the first onset", start, session.asleepStartUtcMs)
        val span = session.asleepEndUtcMs!! - session.asleepStartUtcMs!!
        assertTrue(
            "asleepMs ${session.asleepMs} longer than the asleep span $span",
            session.asleepMs <= span,
        )
        assertEquals("Awake time is the sum of the spans", session.awakeMs, session.awakeSpans.sumOf { it.durationMs })
        assertTrue(
            "asleep + awake ${session.asleepMs + session.awakeMs} longer than the session ${end - start}",
            session.asleepMs + session.awakeMs <= end - start,
        )
    }

    @Test
    fun `sleep totals never exceed the span or the session`() {
        // The wake-up inside a slice: the last slice was counted whole as sleep while asleepUntilMs is
        // the exact moment the firmware code confirmed the wake-up inside it (19->20 Dec: 7.5 s more
        // sleep than asleepEnd - asleepStart, and asleep + awake longer than the session).
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        detector.noteVendorState(awake = true, timestampMs = start + 30 * minute)
        detector.poll(start + 42 * minute + 15_000)
        assertFalse(detector.asleep)

        val session = detector.buildSession("night", start, start + 50 * minute)
        val span = session.asleepEndUtcMs!! - session.asleepStartUtcMs!!
        assertTrue("asleepMs ${session.asleepMs} > span $span", session.asleepMs <= span)
        assertTrue(
            "asleep + awake ${session.asleepMs + session.awakeMs} > session",
            session.asleepMs + session.awakeMs <= 50 * minute,
        )
    }

    @Test
    fun `a night finished while awake still reports the open wake-up`() {
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 0.02f)
        detector.feed(start + 60 * minute, 6 * minute, noiseAmplitude = 3.0f)
        assertFalse(detector.asleep)

        val session = detector.buildSession("morning", start, start + 66 * minute)

        assertEquals(1, session.wakeCount)
        assertEquals(1, session.awakeSpans.size)
        assertTrue("The open wake-up must be closed at the end: ${session.awakeMs}", session.awakeMs >= 5 * minute)
    }

    @Test
    fun `wake-ups accumulate across one night`() {
        val detector = SleepDetector()
        detector.feed(start, 60 * minute, noiseAmplitude = 0.02f)
        detector.feed(start + 60 * minute, 6 * minute, noiseAmplitude = 3.0f)
        detector.feed(start + 70 * minute, 60 * minute, noiseAmplitude = 0.02f)
        detector.feed(start + 130 * minute, 6 * minute, noiseAmplitude = 3.0f)

        assertEquals(2, detector.wakeCount)
        val session = detector.buildSession("night", start, start + 136 * minute)
        assertEquals(2, session.awakeSpans.size)
        assertTrue("Both wake-ups must count: ${session.awakeMs}", session.awakeMs >= 10 * minute)
    }

    @Test
    fun `wakes from the vendor code do not double count sleep or invert awake spans`() {
        // The night of 15→16 Dec: wakes confirmed by the firmware's awake code (through poll, so not
        // the restless branch) left the quiet run unreset. Every re-sleep then added the whole stretch
        // again to asleepTotalMs — 16.4 h asleep inside a 10-hour session — and closed the awake span
        // at a start that preceded it.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        var at = start + 30 * minute
        repeat(3) {
            detector.noteVendorState(awake = true, timestampMs = at + minute)
            detector.poll(at + 12 * minute)
            assertFalse("Ten minutes of the awake code end sleep", detector.asleep)
            detector.noteVendorState(awake = false, timestampMs = at + 12 * minute)
            detector.poll(at + 40 * minute)
            assertTrue("Quiet again puts the wearer back to sleep", detector.asleep)
            at += 40 * minute
        }
        val end = at
        val session = detector.buildSession("night", start, end)

        assertEquals(3, session.wakeCount)
        assertTrue(
            "Asleep ${session.asleepMs / minute} min must fit in ${(end - start) / minute} min",
            session.asleepMs <= end - start,
        )
        assertEquals("Awake time is the sum of the spans", session.awakeMs, session.awakeSpans.sumOf { it.durationMs })
        for (span in session.awakeSpans) {
            assertTrue("Span ${span.startUtcMs}..${span.endUtcMs} is inverted", span.endUtcMs > span.startUtcMs)
        }
        val ordered = session.awakeSpans.sortedBy { it.startUtcMs }
        for (index in 1 until ordered.size) {
            assertTrue("Awake spans overlap", ordered[index].startUtcMs >= ordered[index - 1].endUtcMs)
        }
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
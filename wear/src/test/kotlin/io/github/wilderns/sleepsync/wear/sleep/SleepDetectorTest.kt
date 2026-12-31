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
        assertEquals(
            "Onset is the confirmation minute minus the two-minute margin, not the quiet start",
            start + 8 * minute,
            detector.asleepSinceMs,
        )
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
        assertEquals("Onset is two minutes before the confirming minute", start + 8 * minute, onset)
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
        assertEquals(start + 8 * minute, detector.asleepSinceMs)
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
        assertEquals(start + 8 * minute, session.asleepStartUtcMs)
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
        detector.feed(start + 70 * minute, 50 * minute, noiseAmplitude = 0.02f)
        assertTrue("The wearer fell asleep again", detector.asleep)
        assertEquals("The night still starts where it started", start + 8 * minute, detector.firstAsleepSinceMs)

        val session = detector.buildSession("night", start, start + 120 * minute)
        assertEquals("One night, one wake-up", 1, session.wakeCount)
        assertEquals(1, session.awakeSpans.size)
        assertTrue("Awake time lost: ${session.awakeMs}", session.awakeMs >= 5 * minute)
        assertEquals("Sleep onset lost", start + 8 * minute, session.asleepStartUtcMs)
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
        assertEquals("The night still starts at the first onset", start + 8 * minute, session.asleepStartUtcMs)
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
    fun `walking while asleep confirms the wake-up at once without a 15-minute wait`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue("Night must start asleep", detector.asleep)

        // A trip to the bathroom at 02:30: twelve shoes on the floor are not a stir.
        val walk = start + 150 * minute
        repeat(12) { step -> detector.noteSteps(1, walk + step * 3_000L) }

        assertFalse("Steps must confirm the wake-up at once", detector.asleep)
        assertEquals("One wake-up is recorded", 1, detector.wakeCount)
        assertEquals(
            "Awake from the step that completed the walk",
            walk + 11 * 3_000L,
            detector.awakeSinceMs,
        )
    }

    @Test
    fun `a night-time walk to the bathroom does not mark getting up`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        val walk = start + 150 * minute
        repeat(12) { step -> detector.noteSteps(1, walk + step * 3_000L) }
        assertFalse(detector.asleep)

        // Quiet again, but awake evidence holds for three minutes, then ten quiet minutes re-sleep.
        detector.poll(walk + 15 * minute)

        assertTrue("Quiet after the walk must confirm sleep again", detector.asleep)
        assertNull("A bathroom trip must not mark getting up", detector.gotUpAtMs)
    }

    @Test
    fun `steps after waking mark the moment the wearer got out of bed`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)

        val wake = start + 8 * 60 * minute
        // Getting out of bed and walking about for two minutes: 30 steps, a step burst.
        repeat(30) { step -> detector.noteSteps(1, wake + step * 4_000L) }
        assertFalse("Steps end the sleep", detector.asleep)
        assertNull("The rise is not recorded before the wearer has stayed up", detector.gotUpAtMs)

        // Eleven minutes after the first step the wearer is still active (one more step): confirmed rise.
        val laterStep = wake + 11 * minute
        detector.noteSteps(1, laterStep)

        assertEquals(
            "The rise is dated to where the wake-up walking was confirmed",
            detector.awakeSinceMs,
            detector.gotUpAtMs,
        )
        val session = detector.buildSession("night", start, laterStep + 30_000L)
        assertEquals(
            "The saved night keeps the time the wearer got up",
            detector.gotUpAtMs,
            session.gotUpUtcMs,
        )
    }

    @Test
    fun `using a screen after waking keeps the night from confirming sleep again`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)

        val wake = start + 8 * 60 * minute
        repeat(12) { step -> detector.noteSteps(1, wake + step * 3_000L) }
        assertFalse(detector.asleep)

        // The wearer lies still but picks the phone up every two minutes: not falling asleep.
        var minute = 1
        while (minute <= 12) {
            detector.poll(wake + minute * minute)
            detector.noteScreenActivity(wake + minute * minute)
            minute += 2
        }
        detector.poll(wake + 13 * minute)

        assertFalse("Screen use after waking must not count as sleep", detector.asleep)
        assertNull("No step burst, so no rise is claimed", detector.gotUpAtMs)
    }

    @Test
    fun `the firmware awake verdict stays sticky and stops a re-sleep`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)

        val wake = start + 8 * 60 * minute
        detector.noteVendorState(awake = true, timestampMs = wake)
        detector.poll(wake + 11 * minute)
        assertFalse("Ten minutes of the firmware's awake code end the night", detector.asleep)

        // The vendor sensor only reports on change: no new event, the verdict must still hold.
        detector.poll(wake + 25 * minute)
        assertFalse("A silent sensor must not let sleep confirm while the firmware says awake", detector.asleep)

        detector.noteVendorState(awake = false, timestampMs = wake + 26 * minute)
        detector.poll(wake + 45 * minute)
        assertTrue("Once the firmware drops its awake code, quiet sleep can confirm again", detector.asleep)
    }

    @Test
    fun `returning to bed clears the rise candidate and the next morning records a new one`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        val wake = start + 8 * 60 * minute
        repeat(30) { step -> detector.noteSteps(1, wake + step * 4_000L) }
        detector.noteSteps(1, wake + 11 * minute)
        assertTrue("The first rise was detected", detector.gotUpAtMs != null)

        // The wearer goes back to bed: hold after the last step, then ten quiet minutes confirm
        // sleep and clear the rise candidate (it was a night waking, not a morning).
        detector.poll(wake + 32 * minute)
        assertTrue("Returning to bed confirms sleep again", detector.asleep)
        assertNull("A new sleep clears the previous rise", detector.gotUpAtMs)
        assertNull(
            "A night that is still running carries no got-up time",
            detector.buildSession("night", start, wake + 32 * minute).gotUpUtcMs,
        )
    }

    @Test
    fun `missing samples keep sleep going instead of waking it up`() {
        val detector = SleepDetector()
        detector.feed(start, 30 * minute, noiseAmplitude = 0.02f)
        // Sensor silence for 20 minutes, then samples again.
        detector.feed(start + 50 * minute, 10 * minute, noiseAmplitude = 0.02f)

        assertTrue("A silent sensor is not evidence of being awake", detector.asleep)
    }

    @Test
    fun `a phone screen in use blocks quiet from confirming sleep again`() {
        // 22→23 Dec: the watch confirmed sleep at 23:08 while the phone was actively used until
        // 23:29. The phone reports its screen on for the whole use and on every state heartbeat.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)
        detector.triggerMotion(start + 30 * minute)
        detector.triggerMotion(start + 36 * minute)
        assertFalse("Two triggers confirm the wake-up", detector.asleep)

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 40 * minute)
        for (m in 45..85 step 5) {
            detector.poll(start + (m - 1) * minute)
            detector.notePhoneScreen(screenOn = true, timestampMs = start + m * minute)
        }
        assertFalse("A phone in use is awake evidence, so sleep cannot confirm", detector.asleep)

        detector.notePhoneScreen(screenOn = false, timestampMs = start + 90 * minute)
        detector.poll(start + 99 * minute)
        assertFalse("Three-minute hold plus ten quiet minutes are needed after the screen", detector.asleep)
        detector.poll(start + 104 * minute)
        assertTrue("Once the phone is down and still, sleep can confirm", detector.asleep)
        assertTrue(
            "Onset must follow the phone use, was ${detector.asleepSinceMs}",
            (detector.asleepSinceMs ?: 0) >= start + 100 * minute,
        )
    }

    @Test
    fun `repeated phone screen off heartbeats do not restart the quiet run`() {
        // 30→31 Dec: the phone reported screen off at 22:39 and then repeated the same state on
        // every heartbeat (22:48, 22:51, 22:56, 23:01, 23:05, 23:19). Each repeat used to reset
        // quietRun, so the confirmed onset moved from ~22:50 to 23:30. Only the on→off transition
        // may hold quiet back; a repeated off heartbeat is not new activity.
        val detector = SleepDetector()
        detector.begin(start)
        detector.notePhoneScreen(screenOn = true, timestampMs = start + minute)
        for (m in 5..20 step 5) {
            detector.poll(start + (m - 1) * minute)
            detector.notePhoneScreen(screenOn = true, timestampMs = start + m * minute)
        }
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 21 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 26 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 31 * minute)

        detector.poll(start + 35 * minute)

        assertTrue("Repeated off heartbeats must not postpone sleep", detector.asleep)
        assertEquals(
            "Onset must follow the 22:39 screen-off, not the last heartbeat",
            start + 32 * minute,
            detector.asleepSinceMs,
        )
    }

    @Test
    fun `a brief notification glow while asleep does not wake the night`() {
        // The 23:53 Viber notification lit the phone for 20 s while the wearer was already asleep.
        val detector = SleepDetector()
        detector.feed(start, 80 * minute, noiseAmplitude = 0.02f)
        assertTrue(detector.asleep)
        val onset = detector.asleepSinceMs

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 83 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 83 * minute + 20_000)
        detector.poll(start + 90 * minute)

        assertTrue("A phone notification is not a wake-up", detector.asleep)
        assertEquals("The night onset must not move for a notification", onset, detector.asleepSinceMs)
        assertNull("A notification is not getting out of bed", detector.gotUpAtMs)
    }

    @Test
    fun `a short still block is not the night when a long sleep block follows`() {
        // Reproduction of 22→23 Dec in miniature: 52 quiet minutes at 22:13, wake at 22:47,
        // 70 minutes awake with the phone in hand, then the real 169-minute sleep block.
        val detector = SleepDetector()
        detector.begin(start)
        detector.feed(start, 60 * minute, noiseAmplitude = 0.02f)
        val falseOnset = detector.asleepSinceMs!!
        detector.feed(start + 60 * minute, 6 * minute, noiseAmplitude = 3.0f)
        assertFalse(detector.asleep)
        assertEquals(1, detector.wakeCount)

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 62 * minute)
        for (m in 67..117 step 5) {
            detector.poll(start + (m - 1) * minute)
            detector.notePhoneScreen(screenOn = true, timestampMs = start + m * minute)
        }
        assertFalse("The phone use keeps the night awake", detector.asleep)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 120 * minute)
        detector.poll(start + 135 * minute)
        assertTrue("The real sleep block starts after the phone is down", detector.asleep)
        val realOnset = detector.asleepSinceMs!!
        assertTrue("Real onset $realOnset must be after the phone use", realOnset > start + 120 * minute)

        detector.poll(start + 300 * minute)
        val session = detector.buildSession("night", start, start + 300 * minute)

        assertEquals("The night starts at the real sleep block", realOnset, session.asleepStartUtcMs)
        assertEquals("The early false wake-up is not a wake-up of the night", 0, session.wakeCount)
        assertEquals("Awake spans: false block + real awake time", 1, session.awakeSpans.size)
        assertEquals(
            "Awake time starts at the discarded false onset",
            falseOnset,
            session.awakeSpans.first().startUtcMs,
        )
        assertTrue("Asleep time must be the long block: ${session.asleepMs}", session.asleepMs >= 150 * minute)
        assertTrue(
            "Awake + asleep must fit in the session",
            session.asleepMs + session.awakeMs <= 300 * minute,
        )
    }

    @Test
    fun `an 84-minute first sleep block is part of the night, not a false onset`() {
        // 28→29 Dec: 23:08:58–00:32:58 was a real 84-minute sleep block, but the 90-minute
        // threshold discarded it and the night was reported as starting at 01:27:58.
        val detector = SleepDetector()
        detector.begin(start)
        detector.feed(start, 92 * minute, noiseAmplitude = 0.02f)
        assertTrue(detector.asleep)
        val firstOnset = detector.asleepSinceMs!!
        detector.feed(start + 92 * minute, 6 * minute, noiseAmplitude = 3.0f)
        assertFalse("The first block ends with the restless wake", detector.asleep)
        assertEquals(1, detector.wakeCount)

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 96 * minute)
        for (m in 100..145 step 5) {
            detector.poll(start + (m - 1) * minute)
            detector.notePhoneScreen(screenOn = true, timestampMs = start + m * minute)
        }
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 146 * minute)
        detector.poll(start + 161 * minute)
        assertTrue("The second block confirms after the phone is down", detector.asleep)
        val secondOnset = detector.asleepSinceMs!!
        assertTrue("Second onset $secondOnset must be later than the first $firstOnset", secondOnset > firstOnset)

        detector.poll(start + 400 * minute)
        val session = detector.buildSession("night", start, start + 400 * minute)
        assertEquals("The night starts at the first real block", firstOnset, session.asleepStartUtcMs)
        assertEquals("The first wake is no longer discarded", 1, session.wakeCount)
        assertTrue("Both sleep blocks count: ${session.asleepMs}", session.asleepMs > 300 * minute)
        assertTrue(
            "The awake span starts at the wake, not the false onset",
            session.awakeSpans.first().startUtcMs > firstOnset,
        )
    }

    @Test
    fun `phone use after a real night block confirms the morning wake instead of invalidating it`() {
        // 25 Dec regression: a 7 h sleep block was silently invalidated by 06:55-06:57 phone use,
        // leaving the session open with no gotUp. A block >= 60 min must confirm the wake.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)
        detector.poll(start + 100 * minute)
        assertTrue(detector.asleep)

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 101 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 101 * minute + 155_000)
        assertFalse("The real night ends at the phone-screen wake", detector.asleep)
        assertEquals("The main block records one wake", 1, detector.wakeCount)
        assertNull("No rise yet: the phone use started before the wake", detector.gotUpAtMs)

        // The phone is picked up again after the confirmed wake; ten awake minutes promote the rise.
        detector.notePhoneScreen(screenOn = true, timestampMs = start + 105 * minute)
        detector.poll(start + 116 * minute)
        assertEquals(start + 105 * minute, detector.gotUpAtMs)
    }

    @Test
    fun `session end records the rise after a confirmed wake even before ten awake minutes`() {
        // 25→26 Dec: wake confirmed at 07:14:40, phone use at 07:18:57, window ended 07:20:12.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        detector.poll(start + 100 * minute)
        detector.notePhoneScreen(screenOn = true, timestampMs = start + 101 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 101 * minute + 155_000)
        assertFalse(detector.asleep)
        detector.notePhoneScreen(screenOn = true, timestampMs = start + 105 * minute)
        assertNull("The ten-minute rise threshold has not passed yet", detector.gotUpAtMs)
        detector.finalizeGotUpAtSessionEnd(start + 107 * minute)
        assertEquals(start + 105 * minute, detector.gotUpAtMs)
        val session = detector.buildSession("night", start, start + 107 * minute)
        assertEquals(start + 105 * minute, session.gotUpUtcMs)
    }

    @Test
    fun `a phone screen held on while asleep invalidates the false sleep block`() {
        // 23→24 Dec in miniature: quiet sleep is claimed at 22:35, the phone screen is then used
        // for ~3 minutes (22:43:58-22:47:08), and the real onset is after the phone is put down.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)
        val falseOnset = detector.asleepSinceMs!!

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 12 * minute)
        detector.poll(start + 13 * minute)
        assertFalse("A minute-long screen use breaks the claimed sleep, not a notification", detector.asleep)
        assertEquals("The false block is not a wake-up of the night", 0, detector.wakeCount)
        assertNull("The false block must not promote a rise", detector.gotUpAtMs)

        detector.notePhoneScreen(screenOn = false, timestampMs = start + 15 * minute)
        detector.poll(start + 18 * minute)
        assertFalse("Three-minute hold plus ten quiet minutes are needed after the screen", detector.asleep)
        for (m in 19..40) detector.poll(start + m * minute)
        assertTrue("The real sleep block starts after the phone is down", detector.asleep)
        val realOnset = detector.asleepSinceMs!!
        assertTrue(
            "Onset $realOnset must follow the phone use at ${start + 15 * minute}",
            realOnset > start + 15 * minute,
        )

        detector.poll(start + 400 * minute)
        val session = detector.buildSession("night", start, start + 400 * minute)

        assertEquals("The night starts at the real sleep block", realOnset, session.asleepStartUtcMs)
        assertEquals("No wake-up is recorded for the invalidated block", 0, session.wakeCount)
        assertEquals("The discarded block spans false onset to real onset", 1, session.awakeSpans.size)
        assertEquals(falseOnset, session.awakeSpans.first().startUtcMs)
        assertTrue("Asleep time must be the long block: ${session.asleepMs}", session.asleepMs >= 300 * minute)
        assertNull("No morning rise was claimed", session.gotUpUtcMs)
    }

    @Test
    fun `a late short block after a real night confirms the wake on phone use and still records the rise`() {
        // 27→28 Dec: after the main 02:11-04:48 block and a 04:48 wake, a 05:44-06:52 block was
        // invalidated by 159 s of phone use. It was a real wake, not an early false onset: its
        // invalidation left awakeSince null, so the 07:02 phone use could not promote gotUp and
        // the session would have closed at the window end without a rise.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)
        detector.poll(start + 100 * minute)
        assertTrue(detector.asleep)

        detector.notePhoneScreen(screenOn = true, timestampMs = start + 101 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 101 * minute + 155_000)
        assertFalse(detector.asleep)
        assertEquals("The main block records the first wake", 1, detector.wakeCount)

        // Back to sleep for a shorter block after the main night.
        detector.poll(start + 120 * minute)
        assertTrue("The late block after the main night is sleep", detector.asleep)
        detector.poll(start + 140 * minute)
        assertTrue(detector.asleep)

        // A held phone screen ends that block as a real wake, not as an invalidated false block.
        detector.notePhoneScreen(screenOn = true, timestampMs = start + 141 * minute)
        detector.notePhoneScreen(screenOn = false, timestampMs = start + 141 * minute + 159_000)
        assertFalse(detector.asleep)
        assertEquals("The late block is the second wake", 2, detector.wakeCount)

        // Ten awake minutes and phone use still promote the morning rise.
        detector.notePhoneScreen(screenOn = true, timestampMs = start + 155 * minute)
        assertEquals(start + 155 * minute, detector.gotUpAtMs)
    }

    @Test
    fun `only the current awake stretch counts towards finishing the night`() {
        // 28->29 Dec: an early 84-minute block ended at 00:32 and the main sleep began at 01:27,
        // leaving a 55-minute closed awake span. After the 07:36 wake the cumulative awakeTotalMs
        // said 58 minutes, so the 15-minute morning rule fired after 3 minutes. Only the stretch
        // in progress since the latest wake may count towards that rule.
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 30 * minute)
        assertTrue(detector.asleep)

        detector.noteVendorState(awake = true, timestampMs = start + 30 * minute)
        detector.poll(start + 42 * minute)
        assertFalse(detector.asleep)
        val firstWake = detector.awakeSinceMs!!
        detector.noteVendorState(awake = false, timestampMs = start + 42 * minute)

        // Back to sleep: the first awake stretch closes and stays in awakeTotalMs.
        detector.poll(start + 70 * minute)
        assertTrue(detector.asleep)

        detector.noteVendorState(awake = true, timestampMs = start + 70 * minute)
        detector.poll(start + 82 * minute)
        assertFalse(detector.asleep)
        val lastWake = detector.awakeSinceMs!!
        assertTrue("The latest wake must be later than the first", lastWake > firstWake)
        assertEquals("The current stretch starts at the latest wake", start + 82 * minute, lastWake)
        assertEquals(
            "Only three minutes have passed since the latest wake",
            3 * minute,
            detector.currentAwakeMs(start + 85 * minute),
        )
        assertTrue(
            "The closed early awake stretch still counts in the night's cumulative total",
            detector.awakeTotalMs(start + 85 * minute) > 3 * minute,
        )
    }

    @Test
    fun `phone use after waking promotes the morning rise without steps`() {
        val detector = SleepDetector()
        detector.begin(start)
        detector.poll(start + 11 * minute)
        assertTrue(detector.asleep)

        detector.noteVendorState(awake = true, timestampMs = start + 30 * minute)
        detector.poll(start + 41 * minute)
        assertFalse(detector.asleep)
        val wake = detector.awakeSinceMs!!
        detector.notePhoneScreen(screenOn = true, timestampMs = wake + minute)
        assertNull("Ten awake minutes are required before a rise is claimed", detector.gotUpAtMs)

        detector.poll(wake + 10 * minute)
        assertEquals(
            "The phone moment is the rise once the wearer stayed awake ten minutes",
            wake + minute,
            detector.gotUpAtMs,
        )
    }
}
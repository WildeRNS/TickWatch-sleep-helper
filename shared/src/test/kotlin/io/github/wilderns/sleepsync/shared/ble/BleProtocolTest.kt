package io.github.wilderns.sleepsync.shared.ble

import io.github.wilderns.sleepsync.shared.SleepSchedule
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleProtocolTest {

    private fun roundTrip(body: ByteArray, messageId: Int = 7, chunk: Int = BleFrames.MIN_CHUNK): BleFrames.Received? {
        val reassembler = BleFrames.Reassembler()
        var result: BleFrames.Received? = null
        for (frame in BleFrames.encode(messageId, body, chunk)) {
            result = reassembler.feed(frame) ?: result
        }
        return result
    }

    @Test
    fun `a small message survives the default chunk size`() {
        val body = BridgeMessage.encode(BridgeMessage.State(asleep = true, sinceUtcMs = 1L, minutes = 42))
        val received = roundTrip(body)
        assertEquals(7, received?.messageId)
        assertArrayEquals(body, received?.body)
    }

    @Test
    fun `the settings message keeps the switch value and its origin`() {
        val sent = BridgeMessage.Settings(syncQuiet = false, atUtcMs = 99L, origin = BridgeMessage.ORIGIN_WATCH)
        val decoded = BridgeMessage.decode(BridgeMessage.encode(sent))
        assertEquals(sent, decoded)
    }

    @Test
    fun `a five kilobyte session is reassembled byte for byte`() {
        val body = Random(11).nextBytes(5_000)
        val received = roundTrip(body, messageId = 512, 20)
        assertArrayEquals(body, received?.body)
    }

    @Test
    fun `an empty body still produces one frame`() {
        val frames = BleFrames.encode(3, ByteArray(0))
        assertEquals(1, frames.size)
        val received = BleFrames.Reassembler().feed(frames.single())
        assertEquals(3, received?.messageId)
        assertEquals(0, received?.body?.size)
    }

    @Test
    fun `frames may arrive out of order`() {
        val body = Random(5).nextBytes(300)
        val frames = BleFrames.encode(9, body, 16)
        val reassembler = BleFrames.Reassembler()
        var result: BleFrames.Received? = null
        for (frame in frames.reversed()) {
            result = reassembler.feed(frame) ?: result
        }
        assertArrayEquals(body, result?.body)
    }

    @Test
    fun `a duplicated frame does not corrupt the message`() {
        val body = Random(7).nextBytes(100)
        val frames = BleFrames.encode(11, body, 10)
        val reassembler = BleFrames.Reassembler()
        var result: BleFrames.Received? = null
        for (frame in frames) {
            // Every frame twice: the second copy must be ignored, the first one still counted.
            result = reassembler.feed(frame) ?: result
            result = reassembler.feed(frame) ?: result
        }
        assertArrayEquals(body, result?.body)
    }

    @Test
    fun `two messages interleaved on the wire stay separate`() {
        val first = Random(1).nextBytes(60)
        val second = Random(2).nextBytes(90)
        val a = BleFrames.encode(1, first, 12)
        val b = BleFrames.encode(2, second, 12)
        val reassembler = BleFrames.Reassembler()
        val done = HashMap<Int, ByteArray>()
        for (i in 0 until maxOf(a.size, b.size)) {
            a.getOrNull(i)?.let { frame -> reassembler.feed(frame)?.let { done[it.messageId] = it.body } }
            b.getOrNull(i)?.let { frame -> reassembler.feed(frame)?.let { done[it.messageId] = it.body } }
        }
        assertArrayEquals(first, done[1])
        assertArrayEquals(second, done[2])
    }

    @Test
    fun `a frame with a foreign total restarts the message instead of mixing bytes`() {
        val reassembler = BleFrames.Reassembler()
        val body = ByteArray(40) { it.toByte() }
        val frames = BleFrames.encode(4, body, 10)
        assertNull(reassembler.feed(frames[0]))
        // A different message reusing the id with another total: the partial must be dropped.
        val foreign = BleFrames.encode(4, ByteArray(80), 10)[0]
        assertNull(reassembler.feed(foreign))
        var result: BleFrames.Received? = null
        for (frame in BleFrames.encode(4, body, 10)) {
            result = reassembler.feed(frame) ?: result
        }
        assertArrayEquals(body, result?.body)
    }

    @Test
    fun `messages round trip through json with their type`() {
        val messages = listOf(
            BridgeMessage.State(asleep = true, sinceUtcMs = 100L, minutes = 7, sessionRunning = true, atUtcMs = 5L),
            BridgeMessage.Session("""{"sessionId":"abc"}"""),
            BridgeMessage.Quiet(dnd = true, ringerMode = 1, atUtcMs = 3L, origin = BridgeMessage.ORIGIN_PHONE),
            BridgeMessage.Ack(99),
            BridgeMessage.WakeRequest(atUtcMs = 42L),
            BridgeMessage.Schedule(
                schedule = SleepSchedule(startMinuteOfDay = 1260, endMinuteOfDay = 480, dndWhileSleeping = true),
                atUtcMs = 77L,
                origin = BridgeMessage.ORIGIN_PHONE,
            ),
        )
        for (message in messages) {
            val decoded = BridgeMessage.decode(BridgeMessage.encode(message))
            assertEquals(message, decoded)
        }
    }

    @Test
    fun `a mirrored schedule keeps its window and stamp`() {
        val schedule = SleepSchedule(
            enabled = true,
            startMinuteOfDay = 1290,
            endMinuteOfDay = 500,
            silentModeEnabled = true,
            silentStartMinuteOfDay = 1200,
            silentEndMinuteOfDay = 540,
        )
        val decoded = BridgeMessage.decode(
            BridgeMessage.encode(
                BridgeMessage.Schedule(schedule, atUtcMs = 1234L, origin = BridgeMessage.ORIGIN_WATCH),
            ),
        ) as BridgeMessage.Schedule
        assertEquals(schedule, decoded.schedule)
        assertEquals(1234L, decoded.atUtcMs)
        assertEquals(BridgeMessage.ORIGIN_WATCH, decoded.origin)
    }

    @Test
    fun `the watch state carries its battery level`() {
        val state = BridgeMessage.State(asleep = false, sessionRunning = true, atUtcMs = 1L, batteryPercent = 64)
        val decoded = BridgeMessage.decode(BridgeMessage.encode(state)) as BridgeMessage.State
        assertEquals(64, decoded.batteryPercent)
    }

    @Test
    fun `a state without a battery level still decodes`() {
        val decoded = BridgeMessage.decode(
            """{"kind":"state","asleep":false,"minutes":0,"sessionRunning":false,"atUtcMs":1}""".toByteArray(),
        ) as BridgeMessage.State
        assertNull(decoded.batteryPercent)
    }

    @Test
    fun `garbage on the wire decodes to null rather than throwing`() {
        assertNull(BridgeMessage.decode("not json".toByteArray()))
        assertNull(BridgeMessage.decode("""{"kind":"unknown"}""".toByteArray()))
        assertTrue(BridgeMessage.decode("{}".toByteArray()) == null)
    }

    @Test
    fun `a corrupted frame header claiming too many frames is ignored`() {
        val frame = ByteArray(BleFrames.HEADER_SIZE)
        frame[4] = 0x7f.toByte()
        frame[5] = 0xff.toByte()
        val reassembler = BleFrames.Reassembler()
        assertNull(reassembler.feed(frame))
    }

    @Test
    fun `a watch state carries the session start across the wire`() {
        val state = BridgeMessage.State(
            asleep = false,
            sessionRunning = true,
            sessionStartedUtcMs = 123_456L,
            atUtcMs = 1L,
        )
        val decoded = BridgeMessage.decode(BridgeMessage.encode(state)) as BridgeMessage.State
        assertEquals(123_456L, decoded.sessionStartedUtcMs)
    }
}

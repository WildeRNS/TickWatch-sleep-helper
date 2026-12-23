package io.github.wilderns.sleepsync.shared.ble

import io.github.wilderns.sleepsync.shared.SleepSchedule
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The wire protocol of the watch↔phone bridge.
 *
 * The watch has no internet path of its own any more (Wi-Fi is a toggle the user cannot be asked to
 * keep on), so everything travels over BLE to the phone: live sleep state, finished sessions, DND and
 * silent-mode state. The phone applies the state to Home Assistant and mirrors DND/ringer back.
 *
 * A BLE characteristic write carries at most `MTU - 3` bytes and the default MTU is 23, so one JSON
 * message is split into [BleFrames] and reassembled on the other side.
 */
object BleIds {
    /** Base UUID for the bridge; the last group differs per characteristic. */
    const val SERVICE = "7a1e0000-6b3d-4f2a-9d5c-1f8e2b7c4a10"

    /** Watch → phone: the watch notifies chunks here. */
    const val TO_PHONE = "7a1e0001-6b3d-4f2a-9d5c-1f8e2b7c4a10"

    /** Phone → watch: the phone writes chunks here. */
    const val TO_WATCH = "7a1e0002-6b3d-4f2a-9d5c-1f8e2b7c4a10"
}

/** Session (and only session) JSON, shared so both sides agree on the encoding. */
object BridgeJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encodeSession(session: io.github.wilderns.sleepsync.shared.SleepSession): String =
        json.encodeToString(io.github.wilderns.sleepsync.shared.SleepSession.serializer(), session)

    fun decodeSession(payload: String): io.github.wilderns.sleepsync.shared.SleepSession? =
        runCatching {
            json.decodeFromString(io.github.wilderns.sleepsync.shared.SleepSession.serializer(), payload)
        }.getOrNull()
}

@Serializable
sealed interface BridgeMessage {

    /** What the watch is doing right now; replaces the Home Assistant push from the watch. */
    @Serializable
    @SerialName("state")
    data class State(
        val asleep: Boolean,
        val sinceUtcMs: Long? = null,
        val minutes: Int = 0,
        val sessionRunning: Boolean = false,
        val sessionStartedUtcMs: Long? = null,
        val atUtcMs: Long = 0L,
        /** The watch's own charge level, so the phone can show it without its own battery query. */
        val batteryPercent: Int? = null,
        /** Charging right now: the phone shows a different icon, and tracking is blocked anyway. */
        val charging: Boolean = false,
        /** Wake-ups inside the still-running night: the phone says "awake, the night goes on". */
        val wakeCount: Int = 0,
    ) : BridgeMessage

    /** One finished (or partial) night, as the JSON of a `SleepSession`. */
    @Serializable
    @SerialName("session")
    data class Session(val payload: String) : BridgeMessage

    /**
     * What the phone's screen is doing right now, i.e. is the wearer still using it.
     *
     * The watch only knows motion: lying in bed reading on the phone looks exactly like sleeping, so
     * DND was armed at 22:20 while the wearer was still awake. The phone reports this on every screen
     * change and answers each watch heartbeat with the current value.
     */
    @Serializable
    @SerialName("phone")
    data class Phone(
        val screenOn: Boolean,
        val atUtcMs: Long = 0L,
    ) : BridgeMessage

    /** DND/ringer state, mirrored in both directions; [origin] stops an echo loop. */
    @Serializable
    @SerialName("quiet")
    data class Quiet(
        val dnd: Boolean,
        val ringerMode: Int,
        val atUtcMs: Long = 0L,
        val origin: String,
    ) : BridgeMessage

    /** Bridge settings, mirrored so the switch reads the same on both devices; [origin] stops an echo. */
    @Serializable
    @SerialName("settings")
    data class Settings(
        val syncQuiet: Boolean,
        val atUtcMs: Long = 0L,
        val origin: String,
    ) : BridgeMessage

    /**
     * The auto tracking schedule, mirrored so a change on either device reaches the other.
     *
     * [atUtcMs] is when the wearer last edited it on [origin]: the Data Layer used to be the only path,
     * so a phone without a Wear OS companion could never move the window. The newer edit wins.
     */
    @Serializable
    @SerialName("schedule")
    data class Schedule(
        val schedule: SleepSchedule,
        val atUtcMs: Long = 0L,
        val origin: String,
    ) : BridgeMessage

    /**
     * The wearer says they are up.
     *
     * The phone cannot end a session by itself — the watch owns the night — so the notification's
     * button sends this and the watch stops the way the in-app stop button does: the session is
     * finished, DND is restored and the night is delivered.
     */
    @Serializable
    @SerialName("wake")
    data class WakeRequest(val atUtcMs: Long = 0L) : BridgeMessage

    /** Acknowledgement: the receiving side has stored the message, so the sender may drop it. */
    @Serializable
    @SerialName("ack")
    data class Ack(val messageId: Int) : BridgeMessage

    companion object {
        const val ORIGIN_WATCH = "watch"
        const val ORIGIN_PHONE = "phone"

        val json = Json {
            classDiscriminator = "kind"
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encode(message: BridgeMessage): ByteArray = json.encodeToString(serializer(), message).toByteArray()

        fun decode(bytes: ByteArray): BridgeMessage? =
            runCatching { json.decodeFromString(serializer(), bytes.decodeToString()) }.getOrNull()
    }
}

/**
 * Splits one message into GATT-sized frames and back.
 *
 * Frame layout: `messageId(2) seq(2) total(2) payload`. A message id is reused only after the peer
 * acknowledged it, so a stale duplicate frame cannot corrupt the next message.
 */
object BleFrames {

    const val HEADER_SIZE = 6

    /** A corrupt/forged header cannot make the reassembler allocate an unbounded chunk array. */
    const val MAX_TOTAL_FRAMES = 4096

    /** Smallest usable payload size: default MTU 23 minus the 3-byte ATT header minus our header. */
    const val MIN_CHUNK = 23 - 3 - HEADER_SIZE

    fun encode(messageId: Int, body: ByteArray, maxChunk: Int = MIN_CHUNK): List<ByteArray> {
        val chunkSize = maxChunk.coerceAtLeast(1)
        val total = ((body.size + chunkSize - 1) / chunkSize).coerceAtLeast(1)
        return (0 until total).map { seq ->
            val from = seq * chunkSize
            val to = (from + chunkSize).coerceAtMost(body.size)
            val chunk = if (from <= to) body.copyOfRange(from, to) else ByteArray(0)
            val frame = ByteArray(HEADER_SIZE + chunk.size)
            frame[0] = (messageId ushr 8).toByte()
            frame[1] = messageId.toByte()
            frame[2] = (seq ushr 8).toByte()
            frame[3] = seq.toByte()
            frame[4] = (total ushr 8).toByte()
            frame[5] = total.toByte()
            chunk.copyInto(frame, HEADER_SIZE)
            frame
        }
    }

    /** Collects frames until a message is whole; one instance per direction. */
    class Reassembler {

        private class Partial(val total: Int) {
            val chunks = arrayOfNulls<ByteArray>(total)
            var received = 0
        }

        private val partials = HashMap<Int, Partial>()

        /** @return the message body once its last frame arrived, otherwise null. */
        fun feed(frame: ByteArray): Received? {
            if (frame.size < HEADER_SIZE) return null
            val messageId = ((frame[0].toInt() and 0xFF) shl 8) or (frame[1].toInt() and 0xFF)
            val seq = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
            val total = ((frame[4].toInt() and 0xFF) shl 8) or (frame[5].toInt() and 0xFF)
            if (total <= 0 || total > MAX_TOTAL_FRAMES || seq >= total) return null

            // A frame from a different message under the same id: start over instead of mixing bytes,
            // and keep this frame as the first chunk of the new message.
            if (partials[messageId]?.total?.let { it != total } == true) partials.remove(messageId)
            val partial = partials.getOrPut(messageId) { Partial(total) }
            if (partial.chunks[seq] == null) {
                partial.chunks[seq] = frame.copyOfRange(HEADER_SIZE, frame.size)
                partial.received++
            }
            if (partial.received != partial.total) return null

            partials.remove(messageId)
            val body = ByteArray(partial.chunks.sumOf { it?.size ?: 0 })
            var offset = 0
            for (chunk in partial.chunks) {
                if (chunk == null) return null
                chunk.copyInto(body, offset)
                offset += chunk.size
            }
            return Received(messageId, body)
        }

        fun reset() = partials.clear()
    }

    data class Received(val messageId: Int, val body: ByteArray)
}

package io.github.wilderns.sleepsync.shared.ble

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Messages that have not been acknowledged by the other side yet.
 *
 * Both ends keep one of these, and both keep it on disk: BLE is only up while the two devices are in
 * range, and "the watch recorded a night but the phone was charging in another room" must not mean
 * "the night is gone". Entries leave the queue only on an explicit [BridgeMessage.Ack].
 *
 * Only finished sessions are worth keeping on disk. Snapshots — the quiet state, the sync switch — are
 * re-sent from the current device state whenever the link comes back, so keeping an old copy would only
 * mean replaying a value the user has already changed.
 */
class BridgeOutbox(private val prefs: SharedPreferences) {

    /**
     * Guards [ephemeral] and the read-modify-write of the stored list.
     *
     * The quiet broadcast receiver runs on the main thread while GATT callbacks touch the same
     * outbox from another; an unsynchronised `removeAll {}` on 19 Dec threw
     * "IndexOutOfBoundsException: Index: 1, Size: 1" out of `BridgeOutbox.add` and took the whole
     * watch app down mid-bridge.
     */
    private val lock = Any()

    /** Messages that live only for this process; see the class note. */
    private val ephemeral = mutableListOf<Pair<Int, ByteArray>>()

    @Serializable
    private data class Stored(val id: Int, val body: String)

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Stored.serializer())

    /**
     * Queues [message] and returns the id it was given, so the caller can log or test.
     *
     * [synchronous] commits to disk before returning: a session saved from `onDestroy` has no process
     * left to finish an asynchronous write, and losing it there means losing a whole night.
     */
    fun add(message: BridgeMessage, keep: Boolean = true, synchronous: Boolean = false): Int = synchronized(lock) {
        val id = nextId(synchronous)
        if (!keep) {
            // A snapshot supersedes the previous one of its own type: the current state is re-sent on
            // every reconnect anyway, and keeping each heartbeat's copy left a queue that reported
            // dozens of pending messages while the peer happily acknowledged the newest ones.
            ephemeral.removeAll { kindOf(it.second) == kindOf(message) }
            ephemeral += id to BridgeMessage.encode(message)
            return@synchronized id
        }
        val updated = load().filterNot { it.first == id } + (id to BridgeMessage.encode(message))
        write(updated, synchronous)
        if (updated.size > MAX_MESSAGES) {
            // Oldest first: a bridge that has been down for a week should not grow without a bound.
            write(updated.sortedBy { it.first }.takeLast(MAX_MESSAGES))
            Log.w(TAG, "Outbox over $MAX_MESSAGES messages, dropping the oldest")
        }
        id
    }

    /** Snapshot type, used to supersede the previous copy of the same kind. */
    private fun kindOf(message: BridgeMessage): String = message::class.simpleName ?: message.toString()

    private fun kindOf(payload: ByteArray): String? = BridgeMessage.decode(payload)?.let { it::class.simpleName }

    fun all(): List<Entry> = synchronized(lock) { (load() + ephemeral).map { Entry(it.first, it.second) } }

    fun remove(id: Int) {
        synchronized(lock) {
            ephemeral.removeAll { it.first == id }
            write(load().filterNot { it.first == id })
        }
    }

    fun pendingCount(): Int = synchronized(lock) { load().size + ephemeral.size }

    /** Finished sessions still waiting: what is kept on disk, unlike the re-sent snapshots. */
    fun storedCount(): Int = synchronized(lock) { load().size }

    fun clear() {
        synchronized(lock) {
            ephemeral.clear()
            prefs.edit().remove(KEY_MESSAGES).apply()
        }
    }

    private fun nextId(synchronous: Boolean = false): Int {
        val next = prefs.getInt(KEY_NEXT_ID, 1)
        val edit = prefs.edit().putInt(KEY_NEXT_ID, if (next >= 60_000) 1 else next + 1)
        if (synchronous) edit.commit() else edit.apply()
        return next
    }

    private fun load(): List<Pair<Int, ByteArray>> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        val stored = runCatching { json.decodeFromString(serializer, raw) }.getOrElse {
            Log.e(TAG, "Outbox is corrupted, dropping it", it)
            return emptyList()
        }
        var dropped = false
        val valid = stored.mapNotNull { entry ->
            val payload = runCatching { Base64.decode(entry.body, Base64.NO_WRAP) }.getOrNull()
            // A body the peer cannot parse is never acknowledged, so keeping it would block the queue
            // forever and replay the same bytes at every reconnect. Old protocol revisions left exactly
            // such entries behind. decode() returns null rather than throwing, so check the value.
            if (payload == null || BridgeMessage.decode(payload) == null) {
                dropped = true
                Log.w(TAG, "Dropping message ${entry.id}: not a valid bridge message")
                null
            } else {
                entry.id to payload
            }
        }
        if (dropped) write(valid)
        return valid
    }

    private fun write(entries: List<Pair<Int, ByteArray>>, synchronous: Boolean = false) {
        val stored = entries.map { (id, payload) -> Stored(id, Base64.encodeToString(payload, Base64.NO_WRAP)) }
        val edit = prefs.edit().putString(KEY_MESSAGES, json.encodeToString(serializer, stored))
        if (synchronous) edit.commit() else edit.apply()
    }

    data class Entry(val id: Int, val payload: ByteArray)

    private companion object {
        const val TAG = "BridgeOutbox"
        const val PREFS_KEY = "messages"
        const val KEY_MESSAGES = PREFS_KEY
        const val KEY_NEXT_ID = "next_id"
        const val MAX_MESSAGES = 32
    }
}

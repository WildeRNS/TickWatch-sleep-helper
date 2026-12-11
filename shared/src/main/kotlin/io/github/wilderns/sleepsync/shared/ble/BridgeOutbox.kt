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

    /** Messages that live only for this process; see the class note. */
    private val ephemeral = mutableListOf<Pair<Int, ByteArray>>()

    @Serializable
    private data class Stored(val id: Int, val body: String)

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Stored.serializer())

    /** Queues [message] and returns the id it was given, so the caller can log or test. */
    fun add(message: BridgeMessage, keep: Boolean = true): Int {
        val id = nextId()
        if (!keep) {
            ephemeral += id to BridgeMessage.encode(message)
            return id
        }
        val updated = load().filterNot { it.first == id } + (id to BridgeMessage.encode(message))
        write(updated)
        if (updated.size > MAX_MESSAGES) {
            // Oldest first: a bridge that has been down for a week should not grow without a bound.
            write(updated.sortedBy { it.first }.takeLast(MAX_MESSAGES))
            Log.w(TAG, "Outbox over $MAX_MESSAGES messages, dropping the oldest")
        }
        return id
    }

    fun all(): List<Entry> = (load() + ephemeral).map { Entry(it.first, it.second) }

    fun remove(id: Int) {
        ephemeral.removeAll { it.first == id }
        write(load().filterNot { it.first == id })
    }

    fun pendingCount(): Int = load().size + ephemeral.size

    fun clear() {
        ephemeral.clear()
        prefs.edit().remove(KEY_MESSAGES).apply()
    }

    private fun nextId(): Int {
        val next = prefs.getInt(KEY_NEXT_ID, 1)
        prefs.edit().putInt(KEY_NEXT_ID, if (next >= 60_000) 1 else next + 1).apply()
        return next
    }

    private fun load(): List<Pair<Int, ByteArray>> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString(serializer, raw).map { stored ->
                stored.id to Base64.decode(stored.body, Base64.NO_WRAP)
            }
        }.getOrElse {
            Log.e(TAG, "Outbox is corrupted, dropping it", it)
            emptyList()
        }
    }

    private fun write(entries: List<Pair<Int, ByteArray>>) {
        val stored = entries.map { (id, payload) -> Stored(id, Base64.encodeToString(payload, Base64.NO_WRAP)) }
        prefs.edit().putString(KEY_MESSAGES, json.encodeToString(serializer, stored)).apply()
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

package io.github.wilderens.sleepsync.wear.sync

import android.content.Context
import android.util.Log
import io.github.wilderens.sleepsync.shared.SleepSession
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Sessions that have not reached the phone yet (phone out of range or companion app missing). */
class PendingQueue(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(SleepSession.serializer())

    /**
     * Queues a session.
     *
     * @param synchronous writes with `commit()`. Required when the caller is about to let the
     * process die (`onDestroy`): `apply()` is asynchronous and the write is lost when the process
     * goes away right after it, which silently dropped partial sessions.
     */
    fun add(session: SleepSession, synchronous: Boolean = false) {
        val updated = all().filterNot { it.sessionId == session.sessionId } + session
        val editor = prefs.edit().putString(KEY_SESSIONS, json.encodeToString(listSerializer, updated))
        if (synchronous) editor.commit() else editor.apply()
        Log.i(TAG, "${updated.size} session(s) queued (synchronous=$synchronous)")
    }

    fun all(): List<SleepSession> {
        val raw = prefs.getString(KEY_SESSIONS, null) ?: return emptyList()
        return runCatching { json.decodeFromString(listSerializer, raw) }
            .getOrElse {
                Log.e(TAG, "Queue is corrupted, dropping it", it)
                emptyList()
            }
    }

    fun replace(sessions: List<SleepSession>) {
        prefs.edit()
            .putString(KEY_SESSIONS, json.encodeToString(listSerializer, sessions))
            .apply()
    }

    fun size(): Int = all().size

    private companion object {
        const val PREFS = "sleep_sync_pending"
        const val KEY_SESSIONS = "sessions"
        const val TAG = "PendingQueue"
    }
}

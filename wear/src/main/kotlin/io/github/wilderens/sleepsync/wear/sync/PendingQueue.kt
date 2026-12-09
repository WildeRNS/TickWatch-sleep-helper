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

    fun add(session: SleepSession) {
        val updated = all().filterNot { it.sessionId == session.sessionId } + session
        prefs.edit()
            .putString(KEY_SESSIONS, json.encodeToString(listSerializer, updated))
            .apply()
        Log.i(TAG, "${updated.size} session(s) queued")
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

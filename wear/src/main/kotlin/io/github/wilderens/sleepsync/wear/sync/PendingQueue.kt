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
        val updated = trim(all().filterNot { it.sessionId == session.sessionId } + session)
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

    /**
     * Keeps the queue bounded: one raw session carried 24 649 heart-rate samples and 1.5 MB of
     * preferences, which is silly for a phone that only needs the shape of the night. The newest
     * [MAX_SESSIONS] stay, and every session keeps at most [MAX_HEART_RATE_SAMPLES] evenly spread
     * samples — an hour of night is still visible, the file is a few kilobytes.
     */
    private fun trim(sessions: List<SleepSession>): List<SleepSession> {
        val newestFirst = sessions.sortedByDescending { it.startUtcMs }.take(MAX_SESSIONS)
        return newestFirst.map { session ->
            val samples = session.heartRate
            if (samples.size <= MAX_HEART_RATE_SAMPLES) {
                session
            } else {
                val step = samples.size.toDouble() / MAX_HEART_RATE_SAMPLES
                session.copy(heartRate = (0 until MAX_HEART_RATE_SAMPLES).map { samples[(it * step).toInt()] })
            }
        }
    }

    private companion object {
        const val MAX_SESSIONS = 3
        const val MAX_HEART_RATE_SAMPLES = 360
        const val PREFS = "sleep_sync_pending"
        const val KEY_SESSIONS = "sessions"
        const val TAG = "PendingQueue"
    }
}

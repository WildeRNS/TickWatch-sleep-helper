package io.github.wilderens.sleepsync.mobile.data

import android.content.Context
import android.util.Log
import io.github.wilderens.sleepsync.shared.SleepSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Sleep session storage on the phone: a single JSON file in the app's private directory.
 *
 * Deliberately without Room: for a list of nightly sessions (one record per day) this is enough,
 * and an annotation-processor dependency would not be justified here.
 */
class SleepRepository private constructor(context: Context) {

    private val file = File(context.filesDir, FILE_NAME)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val listSerializer = ListSerializer(SleepSession.serializer())

    private val _sessions = MutableStateFlow<List<SleepSession>>(emptyList())
    val sessions: StateFlow<List<SleepSession>> = _sessions.asStateFlow()

    init {
        _sessions.value = readFromDisk()
    }

    @Synchronized
    fun upsert(session: SleepSession) {
        val current = _sessions.value.filterNot { it.sessionId == session.sessionId } + session
        val sorted = current.sortedByDescending { it.startUtcMs }
        _sessions.value = sorted
        writeToDisk(sorted)
        Log.i(TAG, "Stored session ${session.sessionId}, ${sorted.size} total")
    }

    @Synchronized
    fun remove(sessionId: String) {
        val updated = _sessions.value.filterNot { it.sessionId == sessionId }
        _sessions.value = updated
        writeToDisk(updated)
    }

    private fun readFromDisk(): List<SleepSession> {
        if (!file.exists()) return emptyList()
        return runCatching { json.decodeFromString(listSerializer, file.readText()) }
            .getOrElse {
                Log.e(TAG, "Session file is corrupted, starting empty", it)
                emptyList()
            }
            .sortedByDescending { it.startUtcMs }
    }

    private fun writeToDisk(sessions: List<SleepSession>) {
        runCatching { file.writeText(json.encodeToString(listSerializer, sessions)) }
            .onFailure { Log.e(TAG, "Failed to write sessions", it) }
    }

    companion object {
        private const val FILE_NAME = "sleep_sessions.json"
        private const val TAG = "SleepRepository"

        @Volatile
        private var instance: SleepRepository? = null

        fun get(context: Context): SleepRepository =
            instance ?: synchronized(this) {
                instance ?: SleepRepository(context.applicationContext).also { instance = it }
            }
    }
}

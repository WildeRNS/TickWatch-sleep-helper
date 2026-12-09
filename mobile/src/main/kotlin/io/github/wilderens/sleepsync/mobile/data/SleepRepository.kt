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
 * Сховище сесій сну на телефоні: один JSON-файл у приватному каталозі застосунку.
 *
 * Свідомо без Room: для переліку нічних сесій (один запис на добу) цього достатньо,
 * а залежність від KSP/компілятора анотацій тут не виправдана.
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
        Log.i(TAG, "Збережено сесію ${session.sessionId}, всього ${sorted.size}")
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
                Log.e(TAG, "Файл сесій пошкоджено, починаю з нуля", it)
                emptyList()
            }
            .sortedByDescending { it.startUtcMs }
    }

    private fun writeToDisk(sessions: List<SleepSession>) {
        runCatching { file.writeText(json.encodeToString(listSerializer, sessions)) }
            .onFailure { Log.e(TAG, "Не вдалося записати сесії", it) }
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

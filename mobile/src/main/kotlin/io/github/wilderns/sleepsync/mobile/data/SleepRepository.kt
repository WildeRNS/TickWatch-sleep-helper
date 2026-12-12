package io.github.wilderns.sleepsync.mobile.data

import android.content.Context
import android.util.Log
import io.github.wilderns.sleepsync.shared.SleepSession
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

    /** Sibling of [file]; the new content lands here first and is renamed over the real file. */
    private val stagingFile = File(context.filesDir, "$FILE_NAME.tmp")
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

    /** Drops the whole history: the records a night is worth keeping of live only here. */
    @Synchronized
    fun clear() {
        val removed = _sessions.value.size
        _sessions.value = emptyList()
        writeToDisk(emptyList())
        Log.i(TAG, "Cleared the sleep history: $removed record(s)")
    }

    private fun readFromDisk(): List<SleepSession> {
        if (!file.exists()) return emptyList()
        val parsed = runCatching { json.decodeFromString(listSerializer, file.readText()) }
            .getOrElse { error ->
                // The previous write may have been interrupted; the rename temp file holds the newer copy.
                val recovered = runCatching {
                    json.decodeFromString(listSerializer, stagingFile.readText())
                }.getOrNull()
                if (recovered != null) {
                    Log.w(TAG, "Session file is unreadable, recovered ${recovered.size} from the staging file", error)
                } else {
                    Log.e(TAG, "Session file is corrupted, starting empty", error)
                }
                recovered ?: emptyList()
            }
        return parsed.sortedByDescending { it.startUtcMs }
    }

    private fun writeToDisk(sessions: List<SleepSession>) {
        // writeText() truncates first, so a kill in the middle leaves half a document and every stored
        // session becomes unreadable. Writing a sibling file and renaming it into place makes the
        // switch atomic within one directory.
        val payload = json.encodeToString(listSerializer, sessions)
        runCatching {
            stagingFile.writeText(payload)
            if (!stagingFile.renameTo(file)) {
                file.writeText(payload)
                stagingFile.delete()
            }
        }.onFailure { Log.e(TAG, "Failed to write sessions", it) }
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

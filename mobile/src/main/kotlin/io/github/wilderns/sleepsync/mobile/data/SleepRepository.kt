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
    fun upsert(session: SleepSession): Boolean {
        val current = _sessions.value.filterNot { it.sessionId == session.sessionId } + session
        val sorted = current.sortedByDescending { it.startUtcMs }
        if (!writeToDisk(sorted)) {
            Log.e(TAG, "Session ${session.sessionId} was not stored: disk write failed")
            return false
        }
        _sessions.value = sorted
        Log.i(TAG, "Stored session ${session.sessionId}, ${sorted.size} total")
        return true
    }

    @Synchronized
    fun remove(sessionId: String): Boolean {
        val updated = _sessions.value.filterNot { it.sessionId == sessionId }
        if (!writeToDisk(updated)) return false
        _sessions.value = updated
        return true
    }

    /** Drops the whole history: the records a night is worth keeping of live only here. */
    @Synchronized
    fun clear(): Boolean {
        val removed = _sessions.value.size
        if (!writeToDisk(emptyList())) return false
        _sessions.value = emptyList()
        Log.i(TAG, "Cleared the sleep history: $removed record(s)")
        return true
    }

    private fun readFromDisk(): List<SleepSession> {
        val parsed = if (file.exists()) {
            runCatching { json.decodeFromString(listSerializer, file.readText()) }
                .onFailure { error ->
                    Log.e(TAG, "Session file is corrupted, trying the staging file", error)
                }
                .getOrNull()
        } else {
            null
        }
        if (parsed != null) return parsed.sortedByDescending { it.startUtcMs }
        // A kill between writing the staging file and renaming it leaves the primary absent or old;
        // the newer staging copy is the only place the night still exists.
        val recovered = if (stagingFile.exists()) {
            runCatching { json.decodeFromString(listSerializer, stagingFile.readText()) }
                .onSuccess {
                    Log.w(TAG, "Recovered ${it.size} session(s) from the staging file")
                    // Promote the recovered copy so a later restart does not lose it again.
                    stagingFile.renameTo(file)
                }
                .getOrNull()
        } else {
            null
        }
        return recovered.orEmpty().sortedByDescending { it.startUtcMs }
    }

    private fun writeToDisk(sessions: List<SleepSession>): Boolean {
        // Write a sibling first, fsync it, then rename into place: writeText() truncates the primary
        // first, and a kill mid-write leaves half a JSON document and every stored session unreadable.
        val payload = json.encodeToString(listSerializer, sessions).toByteArray()
        return runCatching {
            java.io.FileOutputStream(stagingFile).use { out ->
                out.write(payload)
                out.fd.sync()
            }
            if (!stagingFile.renameTo(file)) {
                java.io.FileOutputStream(file).use { out ->
                    out.write(payload)
                    out.fd.sync()
                }
                stagingFile.delete()
            }
            true
        }.onFailure { Log.e(TAG, "Failed to write sessions", it) }.getOrDefault(false)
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

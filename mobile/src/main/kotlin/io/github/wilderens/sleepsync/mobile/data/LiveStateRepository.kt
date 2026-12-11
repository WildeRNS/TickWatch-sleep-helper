package io.github.wilderens.sleepsync.mobile.data

import android.content.Context
import io.github.wilderens.sleepsync.shared.LiveSleepState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/**
 * Last tracking state reported by the watch.
 *
 * The watch sends it on every start, stop and asleep/awake transition, so the phone shows the night
 * as it happens instead of waiting for the finished session. Cached on disk because the phone app
 * may be opened long after the message arrived.
 */
class LiveStateRepository private constructor(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(load())
    val state: StateFlow<LiveSleepState?> = _state.asStateFlow()

    private fun load(): LiveSleepState? {
        val raw = prefs.getString(KEY_STATE, null) ?: return null
        return runCatching { json.decodeFromString(LiveSleepState.serializer(), raw) }.getOrNull()
    }

    fun update(state: LiveSleepState) {
        _state.value = state
        prefs.edit().putString(KEY_STATE, json.encodeToString(LiveSleepState.serializer(), state)).apply()
    }

    companion object {
        @Volatile
        private var instance: LiveStateRepository? = null

        fun get(context: Context): LiveStateRepository =
            instance ?: synchronized(this) {
                instance ?: LiveStateRepository(context).also { instance = it }
            }

        private const val PREFS = "live_state"
        private const val KEY_STATE = "state"
    }
}

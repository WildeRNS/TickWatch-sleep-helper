package io.github.wilderns.sleepsync.mobile.data

import android.content.Context
import android.util.Log
import io.github.wilderns.sleepsync.shared.SleepSchedule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/**
 * Auto tracking schedule on the phone.
 *
 * The watch is the source of truth: this is only a cache of the last known state. Edits made here
 * are pushed to the watch; if the watch is offline the change stays local and is flagged as not
 * synced.
 */
class SettingsRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _schedule = MutableStateFlow(loadFromDisk())
    val schedule: StateFlow<SleepSchedule> = _schedule.asStateFlow()

    private val _synced = MutableStateFlow(prefs.getBoolean(KEY_SYNCED, true))
    val synced: StateFlow<Boolean> = _synced.asStateFlow()

    private fun loadFromDisk(): SleepSchedule {
        val raw = prefs.getString(KEY_SCHEDULE, null) ?: return SleepSchedule()
        return runCatching { json.decodeFromString(SleepSchedule.serializer(), raw) }
            .getOrElse { SleepSchedule() }
    }

    /** Local edit from the UI: persisted immediately, synced separately. */
    @Synchronized
    fun updateLocal(schedule: SleepSchedule) {
        _schedule.value = schedule
        prefs.edit()
            .putString(KEY_SCHEDULE, json.encodeToString(SleepSchedule.serializer(), schedule))
            .putBoolean(KEY_SYNCED, false)
            .apply()
        _synced.value = false
    }

    /** State reported by the watch — it wins over the local copy. */
    @Synchronized
    fun onRemoteState(schedule: SleepSchedule) {
        _schedule.value = schedule
        prefs.edit()
            .putString(KEY_SCHEDULE, json.encodeToString(SleepSchedule.serializer(), schedule))
            .putBoolean(KEY_SYNCED, true)
            .apply()
        _synced.value = true
    }

    /** Marks the local copy as confirmed once the bridge reports the watch took it. */
    @Synchronized
    fun markSynced() {
        prefs.edit().putBoolean(KEY_SYNCED, true).apply()
        _synced.value = true
    }

    companion object {
        private const val PREFS = "sleep_schedule_cache"
        private const val KEY_SCHEDULE = "schedule"
        private const val KEY_SYNCED = "synced"
        private const val TAG = "SettingsRepository"

        @Volatile
        private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context).also { instance = it }
            }
    }
}

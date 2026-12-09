package io.github.wilderens.sleepsync.wear.schedule

import android.content.Context
import io.github.wilderens.sleepsync.shared.SleepSchedule
import kotlinx.serialization.json.Json

/** Persistence of the auto tracking schedule on the watch (the watch is the source of truth). */
class SleepScheduleStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): SleepSchedule {
        val raw = prefs.getString(KEY_SCHEDULE, null) ?: return SleepSchedule()
        return runCatching { json.decodeFromString(SleepSchedule.serializer(), raw) }
            .getOrElse { SleepSchedule() }
    }

    fun save(schedule: SleepSchedule) {
        prefs.edit().putString(KEY_SCHEDULE, json.encodeToString(SleepSchedule.serializer(), schedule)).apply()
    }

    private companion object {
        const val PREFS = "sleep_schedule"
        const val KEY_SCHEDULE = "schedule"
    }
}

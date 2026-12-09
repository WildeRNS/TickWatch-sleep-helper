package io.github.wilderens.sleepsync.mobile.data

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_REQUEST_PATH
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_SET_PATH
import io.github.wilderens.sleepsync.shared.SleepSchedule
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json

/**
 * Розклад автотрекінгу на телефоні.
 *
 * Джерело істини — годинник: тут лише кеш останнього відомого стану. Зміни з телефона
 * летять на годинник; якщо його немає в мережі, зміна лишається локальною і позначається
 * як несинхронізована.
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

    /** Локальна зміна з UI: зберігаємо одразу, синхронізуємо окремо. */
    fun updateLocal(schedule: SleepSchedule) {
        _schedule.value = schedule
        prefs.edit()
            .putString(KEY_SCHEDULE, json.encodeToString(SleepSchedule.serializer(), schedule))
            .putBoolean(KEY_SYNCED, false)
            .apply()
        _synced.value = false
    }

    /** Стан, який надіслав годинник — він головніший за локальний. */
    fun onRemoteState(schedule: SleepSchedule) {
        _schedule.value = schedule
        prefs.edit()
            .putString(KEY_SCHEDULE, json.encodeToString(SleepSchedule.serializer(), schedule))
            .putBoolean(KEY_SYNCED, true)
            .apply()
        _synced.value = true
    }

    suspend fun push() {
        val payload = json.encodeToString(SleepSchedule.serializer(), _schedule.value).toByteArray()
        val delivered = sendToNodes(SLEEP_SCHEDULE_SET_PATH, payload)
        if (delivered) {
            prefs.edit().putBoolean(KEY_SYNCED, true).apply()
            _synced.value = true
        }
    }

    suspend fun request() {
        sendToNodes(SLEEP_SCHEDULE_REQUEST_PATH, ByteArray(0))
    }

    private suspend fun sendToNodes(path: String, payload: ByteArray): Boolean = try {
        val nodes = Wearable.getNodeClient(appContext).connectedNodes.await()
        if (nodes.isEmpty()) {
            Log.i(TAG, "Немає підключених вузлів для $path")
            false
        } else {
            var ok = false
            nodes.forEach { node ->
                Wearable.getMessageClient(appContext)
                    .sendMessage(node.id, path, payload)
                    .await()
                Log.i(TAG, "$path надіслано на ${node.displayName}")
                ok = true
            }
            ok
        }
    } catch (t: Throwable) {
        Log.e(TAG, "Не вдалося надіслати $path", t)
        false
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

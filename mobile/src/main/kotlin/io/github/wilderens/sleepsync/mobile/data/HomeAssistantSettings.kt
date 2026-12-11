package io.github.wilderens.sleepsync.mobile.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where and how the phone reports sleep to Home Assistant.
 *
 * The app writes to existing helpers instead of pushing a bare state through the states API, because
 * a state set that way lives only in memory: Home Assistant forgets it on restart and the entity is
 * missing from the registry. Helpers are real entities, so they survive a restart; the template
 * binary_sensor built on top of them is what automations should use.
 */
data class HomeAssistantSettings(
    val enabled: Boolean = false,
    val baseUrl: String = "http://homeassistant.local:8123",
    /** Long-lived access token of an admin user; never logged, never shown unmasked. */
    val token: String = "",
    val sleepEntity: String = "input_boolean.watch_sleep",
    val sinceEntity: String = "input_datetime.watch_sleep_since",
    val minutesEntity: String = "input_number.watch_sleep_minutes",
) {
    val configured: Boolean get() = baseUrl.isNotBlank() && token.isNotBlank() && sleepEntity.isNotBlank()
}

/** Persistence for [HomeAssistantSettings]. */
class HomeAssistantStore private constructor(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<HomeAssistantSettings> = _settings.asStateFlow()

    private fun load() = HomeAssistantSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        baseUrl = prefs.getString(KEY_BASE_URL, null) ?: HomeAssistantSettings().baseUrl,
        token = prefs.getString(KEY_TOKEN, null).orEmpty(),
        sleepEntity = prefs.getString(KEY_SLEEP_ENTITY, null) ?: HomeAssistantSettings().sleepEntity,
        sinceEntity = prefs.getString(KEY_SINCE_ENTITY, null) ?: HomeAssistantSettings().sinceEntity,
        minutesEntity = prefs.getString(KEY_MINUTES_ENTITY, null) ?: HomeAssistantSettings().minutesEntity,
    )

    fun save(settings: HomeAssistantSettings) {
        _settings.value = settings
        prefs.edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_BASE_URL, settings.baseUrl)
            .putString(KEY_TOKEN, settings.token)
            .putString(KEY_SLEEP_ENTITY, settings.sleepEntity)
            .putString(KEY_SINCE_ENTITY, settings.sinceEntity)
            .putString(KEY_MINUTES_ENTITY, settings.minutesEntity)
            .apply()
    }

    /** Last state that could not be published, retried on the next transition or app start. */
    fun pending(): String? = prefs.getString(KEY_PENDING, null)

    fun setPending(payload: String?) {
        prefs.edit().putString(KEY_PENDING, payload).apply()
    }

    companion object {
        @Volatile
        private var instance: HomeAssistantStore? = null

        fun get(context: Context): HomeAssistantStore =
            instance ?: synchronized(this) {
                instance ?: HomeAssistantStore(context).also { instance = it }
            }

        private const val PREFS = "home_assistant"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_SLEEP_ENTITY = "sleep_entity"
        private const val KEY_SINCE_ENTITY = "since_entity"
        private const val KEY_MINUTES_ENTITY = "minutes_entity"
        private const val KEY_PENDING = "pending"
    }
}

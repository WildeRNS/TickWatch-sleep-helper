package io.github.wilderns.sleepsync.shared.ha

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where and how sleep is reported to Home Assistant.
 *
 * [PublishMode.STATE] writes one `binary_sensor` through the states API: it needs no Home Assistant
 * configuration at all, carries the state and its attributes and is recorded in history, but it is
 * not a registry entity, so a Home Assistant restart drops it until the next publish recreates it.
 *
 * [PublishMode.HELPERS] writes `input_boolean` + `input_datetime` + `input_number`: those survive a
 * restart, but they must exist in Home Assistant first — like every helper they are created in the
 * UI (Settings → Devices & services → Helpers) and live in Home Assistant's own registry, not in
 * `configuration.yaml`.
 */
enum class PublishMode {
    /** One `binary_sensor` written through the states API: no Home Assistant configuration needed. */
    STATE,

    /** `input_boolean` + `input_datetime` + `input_number`, which requires those helpers to exist. */
    HELPERS,
}

data class HomeAssistantSettings(
    val enabled: Boolean = false,
    val mode: PublishMode = PublishMode.STATE,
    /** Example placeholder only: the real address is entered on the device and never committed. */
    val baseUrl: String = "http://homeassistant.local:8123",
    /** Long-lived access token of an admin user; never logged, never shown unmasked. */
    val token: String = "",
    /** Entity written in [PublishMode.STATE] mode. */
    val sleepEntity: String = "binary_sensor.watch_sleep",
    /** Boolean written in [PublishMode.HELPERS] mode. */
    val booleanEntity: String = "input_boolean.watch_sleep",
    val sinceEntity: String = "input_datetime.watch_sleep_since",
    val minutesEntity: String = "input_number.watch_sleep_minutes",
    /**
     * The last finished night is written into helpers (see [NightReport]) so it survives a Home
     * Assistant restart; the `sensor.*` ids below are the template sensors the phone reads back,
     * and the last fallback when only the states-API copy exists (older setup).
     */
    val nightStartEntity: String = NightReport.START_HELPER,
    val nightEndEntity: String = NightReport.END_HELPER,
    val nightTotalEntity: String = NightReport.TOTAL_HELPER,
    val nightEntity: String = "sensor.watch_sleep_night",
    val fellAsleepEntity: String = "sensor.watch_sleep_fell_asleep",
    val wokeUpEntity: String = "sensor.watch_sleep_woke_up",
    val totalEntity: String = "sensor.watch_sleep_total",
) {
    val configured: Boolean get() = baseUrl.isNotBlank() && token.isNotBlank() && sleepEntity.isNotBlank()
}

/** A state that did not reach Home Assistant yet: retried on network, charge, app start and alarms. */
data class PendingPublish(val asleep: Boolean, val sinceUtcMs: Long?, val minutes: Int) {

    val signature: String get() = "$asleep:${sinceUtcMs ?: 0L}:$minutes"

    fun encode(): String = "$asleep|${sinceUtcMs ?: 0L}|$minutes"

    companion object {
        fun decode(raw: String?): PendingPublish? {
            val parts = raw?.split('|') ?: return null
            if (parts.size != 3) return null
            val asleep = parts[0].toBooleanStrictOrNull() ?: return null
            val since = parts[1].toLongOrNull() ?: return null
            val minutes = parts[2].toIntOrNull() ?: return null
            return PendingPublish(asleep, since.takeIf { it > 0L }, minutes)
        }
    }
}

/** Persistence for [HomeAssistantSettings]. */
class HomeAssistantStore private constructor(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<HomeAssistantSettings> = _settings.asStateFlow()

    private fun load() = HomeAssistantSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        mode = runCatching { PublishMode.valueOf(prefs.getString(KEY_MODE, null) ?: PublishMode.STATE.name) }
            .getOrDefault(PublishMode.STATE),
        baseUrl = prefs.getString(KEY_BASE_URL, null) ?: HomeAssistantSettings().baseUrl,
        token = prefs.getString(KEY_TOKEN, null).orEmpty(),
        sleepEntity = prefs.getString(KEY_SLEEP_ENTITY, null) ?: HomeAssistantSettings().sleepEntity,
        booleanEntity = prefs.getString(KEY_BOOLEAN_ENTITY, null) ?: HomeAssistantSettings().booleanEntity,
        sinceEntity = prefs.getString(KEY_SINCE_ENTITY, null) ?: HomeAssistantSettings().sinceEntity,
        minutesEntity = prefs.getString(KEY_MINUTES_ENTITY, null) ?: HomeAssistantSettings().minutesEntity,
        nightStartEntity = prefs.getString(KEY_NIGHT_START_ENTITY, null) ?: HomeAssistantSettings().nightStartEntity,
        nightEndEntity = prefs.getString(KEY_NIGHT_END_ENTITY, null) ?: HomeAssistantSettings().nightEndEntity,
        nightTotalEntity = prefs.getString(KEY_NIGHT_TOTAL_ENTITY, null) ?: HomeAssistantSettings().nightTotalEntity,
        nightEntity = prefs.getString(KEY_NIGHT_ENTITY, null) ?: HomeAssistantSettings().nightEntity,
        fellAsleepEntity = prefs.getString(KEY_FELL_ASLEEP_ENTITY, null) ?: HomeAssistantSettings().fellAsleepEntity,
        wokeUpEntity = prefs.getString(KEY_WOKE_UP_ENTITY, null) ?: HomeAssistantSettings().wokeUpEntity,
        totalEntity = prefs.getString(KEY_TOTAL_ENTITY, null) ?: HomeAssistantSettings().totalEntity,
    )

    fun save(settings: HomeAssistantSettings) {
        _settings.value = settings
        prefs.edit()
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_MODE, settings.mode.name)
            .putString(KEY_BASE_URL, settings.baseUrl)
            .putString(KEY_TOKEN, settings.token)
            .putString(KEY_SLEEP_ENTITY, settings.sleepEntity)
            .putString(KEY_BOOLEAN_ENTITY, settings.booleanEntity)
            .putString(KEY_SINCE_ENTITY, settings.sinceEntity)
            .putString(KEY_MINUTES_ENTITY, settings.minutesEntity)
            .putString(KEY_NIGHT_START_ENTITY, settings.nightStartEntity)
            .putString(KEY_NIGHT_END_ENTITY, settings.nightEndEntity)
            .putString(KEY_NIGHT_TOTAL_ENTITY, settings.nightTotalEntity)
            .putString(KEY_NIGHT_ENTITY, settings.nightEntity)
            .putString(KEY_FELL_ASLEEP_ENTITY, settings.fellAsleepEntity)
            .putString(KEY_WOKE_UP_ENTITY, settings.wokeUpEntity)
            .putString(KEY_TOTAL_ENTITY, settings.totalEntity)
            .apply()
    }

    /** Last state that never reached Home Assistant; retried until it does. */
    fun pending(): PendingPublish? = PendingPublish.decode(prefs.getString(KEY_PENDING, null))

    fun setPending(payload: PendingPublish?) {
        prefs.edit().putString(KEY_PENDING, payload?.encode()).apply()
    }

    /** How many retries have been spent on the current pending state, so a dead endpoint stops trying. */
    fun retryCount(): Int = prefs.getInt(KEY_RETRIES, 0)

    fun setRetryCount(count: Int) {
        prefs.edit().putInt(KEY_RETRIES, count).apply()
    }

    /** Session id whose night did not reach Home Assistant yet; retried on the next publish. */
    fun pendingNight(): String? = prefs.getString(KEY_PENDING_NIGHT, null)

    fun setPendingNight(sessionId: String?) {
        prefs.edit().putString(KEY_PENDING_NIGHT, sessionId).apply()
    }

    /** Identity of the night last written, so an unchanged night is not posted again on every wake. */
    fun nightSignature(): String? = prefs.getString(KEY_NIGHT_SIGNATURE, null)

    fun setNightSignature(signature: String?) {
        prefs.edit().putString(KEY_NIGHT_SIGNATURE, signature).apply()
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
        private const val KEY_MODE = "mode"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_SLEEP_ENTITY = "sleep_entity"
        private const val KEY_BOOLEAN_ENTITY = "boolean_entity"
        private const val KEY_SINCE_ENTITY = "since_entity"
        private const val KEY_MINUTES_ENTITY = "minutes_entity"
        private const val KEY_PENDING = "pending"
        private const val KEY_RETRIES = "retries"
        private const val KEY_NIGHT_ENTITY = "night_entity"
        private const val KEY_NIGHT_START_ENTITY = "night_start_entity"
        private const val KEY_NIGHT_END_ENTITY = "night_end_entity"
        private const val KEY_NIGHT_TOTAL_ENTITY = "night_total_entity"
        private const val KEY_FELL_ASLEEP_ENTITY = "fell_asleep_entity"
        private const val KEY_WOKE_UP_ENTITY = "woke_up_entity"
        private const val KEY_TOTAL_ENTITY = "total_entity"
        private const val KEY_PENDING_NIGHT = "pending_night"
        private const val KEY_NIGHT_SIGNATURE = "night_signature"
    }
}

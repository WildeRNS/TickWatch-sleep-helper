package io.github.wilderns.sleepsync.shared.ha

import android.util.Log
import io.github.wilderns.sleepsync.shared.SleepSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Minimal Home Assistant REST client — no third-party HTTP stack, the app talks plain JSON over
 * [HttpURLConnection].
 *
 * Two ways of reporting one night, see [PublishMode]: a single `binary_sensor` written through the
 * states API (no Home Assistant configuration, state plus attributes, recreated on every publish) or
 * three helper writes (`input_boolean`, `input_datetime`, `input_number`) that need those helpers to
 * exist but survive a Home Assistant restart and can be read by a template sensor.
 *
 * Next to that live state the phone writes the last finished night itself — span, fell asleep,
 * woke up and total sleep — as four `sensor.*` states, see [NightReport].
 */
class HomeAssistantClient(private val settings: HomeAssistantSettings) {

    sealed interface Result {
        data object Success : Result
        data class Failure(val message: String) : Result
    }

    /** What the phone shows as "last night", read back from Home Assistant. */
    data class LastNight(
        val asleep: Boolean,
        val since: String?,
        val minutes: Int,
        /** Whole-night span as `22:00 – 07:06` (see [NightReport.NIGHT_ENTITY]). */
        val nightRange: String? = null,
        /** Local clock of the first moment sleep was detected. */
        val fellAsleep: String? = null,
        /** Local clock of the last moment sleep was still detected. */
        val wokeUp: String? = null,
        /** Total detected sleep of that night, in minutes. */
        val totalMinutes: Int? = null,
    )

    /** The four per-night sensors, as read back from Home Assistant. */
    private data class NightFields(
        val range: String?,
        val fellAsleep: String?,
        val wokeUp: String?,
        val totalMinutes: Int?,
    )

    /**
     * Read the last sleep back from Home Assistant — this is how the phone shows a night without the
     * Wear OS Data Layer, which has no node to talk to when the phone has no companion app.
     *
     * Returns null when the entities are missing or Home Assistant is unreachable; the caller shows
     * "unknown" rather than an error, because a missing night is not a failure of the phone app.
     */
    suspend fun lastNight(): LastNight? = withContext(Dispatchers.IO) {
        try {
            val live = when (settings.mode) {
                PublishMode.HELPERS -> {
                    val asleep = entityState(settings.booleanEntity) == "on"
                    val since = readState(settings.sinceEntity)?.state
                    val minutes = readState(settings.minutesEntity)?.state?.toDoubleOrNull()?.toInt()
                    LastNight(asleep, since, minutes ?: 0)
                }

                PublishMode.STATE -> {
                    val state = readState(settings.sleepEntity)
                    state?.let {
                        LastNight(
                            asleep = it.state == "on",
                            since = it.attributes["asleep_since"],
                            minutes = it.attributes["asleep_minutes"]?.toDoubleOrNull()?.toInt() ?: 0,
                        )
                    }
                }
            }
            val night = readNight()
            when {
                live != null -> live.copy(
                    nightRange = night?.range,
                    fellAsleep = night?.fellAsleep,
                    wokeUp = night?.wokeUp,
                    totalMinutes = night?.totalMinutes,
                )
                // The live boolean may be gone (Home Assistant restarted), the night sensors may not.
                night != null -> LastNight(
                    asleep = false,
                    since = null,
                    minutes = 0,
                    nightRange = night.range,
                    fellAsleep = night.fellAsleep,
                    wokeUp = night.wokeUp,
                    totalMinutes = night.totalMinutes,
                )
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read the last night", e)
            null
        }
    }

    /**
     * Reads the night back: the three helpers are the source of truth (they survive a Home
     * Assistant restart). The `sensor.*` template sensors carry the same values; when the helpers
     * hold nothing yet (an older setup that only wrote states), the sensors themselves are read.
     */
    private fun readNight(): NightFields? {
        val facts = NightReport.fromHelpers(
            readState(settings.nightStartEntity)?.state,
            readState(settings.nightEndEntity)?.state,
            readState(settings.nightTotalEntity)?.state,
        )
        if (facts != null) {
            return NightFields(facts.range, facts.fellAsleep, facts.wokeUp, facts.totalMinutes)
        }
        val range = readState(settings.nightEntity)?.state?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
        val total = readState(settings.totalEntity)?.state?.toDoubleOrNull()?.toInt()
        if (range == null && total == null) return null
        return NightFields(
            range = range,
            fellAsleep = clockOf(readState(settings.fellAsleepEntity)?.state),
            wokeUp = clockOf(readState(settings.wokeUpEntity)?.state),
            totalMinutes = total,
        )
    }

    /** Turns a `2026-12-18T22:00:37+02:00` timestamp into the local `22:00` clock. */
    private fun clockOf(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val parsed = runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(raw)
        }.getOrNull() ?: return null
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(parsed)
    }

    private class EntityState(val state: String, val attributes: Map<String, String>)

    private fun readState(entity: String): EntityState? {
        val connection = open("/api/states/$entity")
        return try {
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val root = Json.parseToJsonElement(body).jsonObject
            val attributes = root["attributes"]?.jsonObject?.entries
                ?.associate { entry ->
                    entry.key to (runCatching { entry.value.jsonPrimitive.content }.getOrNull()
                        ?: entry.value.toString())
                }
                .orEmpty()
            EntityState(root["state"]?.jsonPrimitive?.content.orEmpty(), attributes)
        } catch (e: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    /** Read-only check for the settings screen: token accepted, API reachable. */
    suspend fun ping(): Result = withContext(Dispatchers.IO) {
        try {
            val connection = open("/api/")
            val code = connection.responseCode
            connection.disconnect()
            if (code in 200..299) Result.Success else Result.Failure("HTTP $code")
        } catch (e: Exception) {
            Result.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Publish one sample of the night.
     *
     * @param asleep whether the watch currently considers the wearer asleep
     * @param sinceUtcMs moment sleep started, or null when awake
     * @param minutes minutes slept in the current session
     */
    suspend fun publish(asleep: Boolean, sinceUtcMs: Long?, minutes: Int): Result = withContext(Dispatchers.IO) {
        try {
            return@withContext when (settings.mode) {
                PublishMode.STATE -> publishState(asleep, sinceUtcMs, minutes)
                PublishMode.HELPERS -> publishHelpers(asleep, sinceUtcMs, minutes)
            }
        } catch (e: Exception) {
            Result.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Publish the last finished night (see [NightReport]): the moment sleep started and the moment
     * it ended into two `input_datetime` helpers, the total detected sleep into an `input_number`.
     * Registry helpers survive a Home Assistant restart; the template sensors that expose them are
     * configured in Home Assistant itself.
     */
    suspend fun publishNight(session: SleepSession): Result = withContext(Dispatchers.IO) {
        try {
            val values = NightReport.values(session)
            // A service call for a missing helper still answers 200 with an empty change list.
            for (entity in listOf(settings.nightStartEntity, settings.nightEndEntity, settings.nightTotalEntity)) {
                if (readState(entity) == null) {
                    return@withContext Result.Failure("$entity does not exist in Home Assistant")
                }
            }
            val start = callService(
                "input_datetime",
                "set_datetime",
                "\"entity_id\":\"${settings.nightStartEntity}\",\"datetime\":\"${values.startStamp}\"",
            )
            if (start !is HttpResult.Ok) return@withContext Result.Failure(start.describe())
            val end = callService(
                "input_datetime",
                "set_datetime",
                "\"entity_id\":\"${settings.nightEndEntity}\",\"datetime\":\"${values.endStamp}\"",
            )
            if (end !is HttpResult.Ok) return@withContext Result.Failure(end.describe())
            val total = callService(
                "input_number",
                "set_value",
                "\"entity_id\":\"${settings.nightTotalEntity}\",\"value\":${values.minutes}",
            )
            if (total !is HttpResult.Ok) return@withContext Result.Failure(total.describe())

            // Read all three back: the service calls answer 200 even when the helper ignored the
            // value (a missing helper is checked above, but a rejected timestamp was not).
            val storedStart = entityState(settings.nightStartEntity)
            if (storedStart != values.startStamp) {
                return@withContext Result.Failure("${settings.nightStartEntity} reported $storedStart, expected ${values.startStamp}")
            }
            val storedEnd = entityState(settings.nightEndEntity)
            if (storedEnd != values.endStamp) {
                return@withContext Result.Failure("${settings.nightEndEntity} reported $storedEnd, expected ${values.endStamp}")
            }
            val stored = entityState(settings.nightTotalEntity)?.toDoubleOrNull()?.toInt()
            if (stored != values.minutes) {
                return@withContext Result.Failure("${settings.nightTotalEntity} reported $stored, expected ${values.minutes}")
            }
            Result.Success
        } catch (e: Exception) {
            Result.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Write the state of one binary_sensor; no helpers, no Home Assistant configuration needed. */
    private fun publishState(asleep: Boolean, sinceUtcMs: Long?, minutes: Int): Result {
        val entity = settings.sleepEntity
        val expected = if (asleep) "on" else "off"
        val attributes = buildString {
            append("\"friendly_name\":\"Watch sleep\"")
            append(",\"device_class\":\"occupancy\"")
            append(",\"source\":\"TicWatch sleep helper\"")
            append(",\"asleep_minutes\":").append(minutes)
            if (sinceUtcMs != null) append(",\"asleep_since\":\"").append(stampIso(sinceUtcMs)).append('"')
            append(",\"updated_at\":\"").append(stampIso(System.currentTimeMillis())).append('"')
        }
        val posted = postJson("/api/states/$entity", "{\"state\":\"$expected\",\"attributes\":{$attributes}}")
        if (posted !is HttpResult.Ok) return Result.Failure(posted.describe())

        val updated = entityState(entity)
        return if (updated == expected) {
            Result.Success
        } else {
            Result.Failure("$entity reported $updated, expected $expected")
        }
    }

    /** Write the three helpers; the caller must have created them first. */
    private fun publishHelpers(asleep: Boolean, sinceUtcMs: Long?, minutes: Int): Result {
        // A service call for an entity that does not exist still answers 200 with an empty change
        // list, so the boolean is checked explicitly — otherwise a typo in an entity id would look
        // like a successful publish forever.
        val current = entityState(settings.booleanEntity)
            ?: return Result.Failure("${settings.booleanEntity} does not exist in Home Assistant")

        val booleanCall = callService(
            "input_boolean",
            if (asleep) "turn_on" else "turn_off",
            "\"entity_id\":\"${settings.booleanEntity}\"",
        )
        if (booleanCall !is HttpResult.Ok) return Result.Failure(booleanCall.describe())

        if (asleep && sinceUtcMs != null) {
            val since = stamp(sinceUtcMs)
            val sinceCall = callService(
                "input_datetime",
                "set_datetime",
                "\"entity_id\":\"${settings.sinceEntity}\",\"datetime\":\"$since\"",
            )
            if (sinceCall !is HttpResult.Ok) return Result.Failure(sinceCall.describe())
            // A service call for an entity that exists always answers 200, even when nothing changed;
            // read the value back so a rejected timestamp cannot pass as a successful publish.
            val storedSince = entityState(settings.sinceEntity)
            if (storedSince != since) {
                return Result.Failure("${settings.sinceEntity} reported $storedSince after setting $since")
            }
        }
        val minutesCall = callService(
            "input_number",
            "set_value",
            "\"entity_id\":\"${settings.minutesEntity}\",\"value\":$minutes",
        )
        if (minutesCall !is HttpResult.Ok) return Result.Failure(minutesCall.describe())
        val storedMinutes = entityState(settings.minutesEntity)?.toDoubleOrNull()?.toInt()
        if (storedMinutes != minutes) {
            return Result.Failure("${settings.minutesEntity} reported $storedMinutes, expected $minutes")
        }

        val expected = if (asleep) "on" else "off"
        val updated = entityState(settings.booleanEntity)
        return if (updated == expected) {
            Result.Success
        } else {
            Result.Failure("${settings.booleanEntity} stayed $current, expected $expected")
        }
    }

    /** Current state of an entity, or null when Home Assistant does not know it. */
    private fun entityState(entityId: String): String? {
        val connection = open("/api/states/$entityId")
        return try {
            if (connection.responseCode == 404) {
                null
            } else {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                JSON.parseToJsonElement(body).jsonObject["state"]?.jsonPrimitive?.content
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read $entityId", e)
            null
        } finally {
            connection.disconnect()
        }
    }

    private sealed interface HttpResult {
        data object Ok : HttpResult
        data class Error(val code: Int, val body: String) : HttpResult
        data class Failed(val message: String) : HttpResult

        fun describe(): String = when (this) {
            is Ok -> "ok"
            is Error -> "HTTP $code ${body.take(120)}"
            is Failed -> message
        }
    }

    private fun callService(domain: String, service: String, body: String): HttpResult {
        val result = postJson("/api/services/$domain/$service", "{$body}")
        if (result is HttpResult.Error) Log.w(TAG, "HA $domain.$service answered ${result.code}")
        return result
    }

    /** POST a JSON body and report the HTTP outcome; the body is never logged (it may hold no tokens, but keep it short anyway). */
    private fun postJson(path: String, body: String): HttpResult {
        val connection = open(path)
        return try {
            val payload = body.toByteArray()
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            if (code in 200..299) {
                HttpResult.Ok
            } else {
                val text = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                Log.w(TAG, "HA $path answered $code: ${text.take(200)}")
                HttpResult.Error(code, text)
            }
        } catch (e: IOException) {
            Log.w(TAG, "HA $path failed", e)
            HttpResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(path: String): HttpURLConnection {
        val url = URL(settings.baseUrl.trimEnd('/') + path)
        return (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer ${settings.token}")
        }
    }

    /** Home Assistant accepts a local timestamp here; the watch and the phone share a time zone. */
    private fun stamp(utcMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(utcMs))

    /** ISO 8601 with the local offset, the form Home Assistant shows for a `since` attribute. */
    private fun stampIso(utcMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(utcMs))

    private companion object {
        const val TAG = "HomeAssistant"
        val JSON = Json { ignoreUnknownKeys = true }
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 8_000
    }
}

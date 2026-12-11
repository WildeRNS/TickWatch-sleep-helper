package io.github.wilderens.sleepsync.mobile.ha

import android.util.Log
import io.github.wilderens.sleepsync.mobile.data.HomeAssistantSettings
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
 * Sleep is published as three helper writes and not as a single states call: `input_boolean` carries
 * the boolean, `input_datetime` the moment of falling asleep and `input_number` the minutes slept, so
 * a template binary_sensor on the Home Assistant side can expose both the state and its attributes
 * and survive a Home Assistant restart.
 */
class HomeAssistantClient(private val settings: HomeAssistantSettings) {

    sealed interface Result {
        data object Success : Result
        data class Failure(val message: String) : Result
    }

    /** Read-only check for the settings screen: token accepted, API reachable. */
    suspend fun ping(): Result = withContext(Dispatchers.IO) {
        try {
            val connection = open("/api/")
            val code = connection.responseCode
            connection.disconnect()
            if (code in 200..299) Result.Success else Result.Failure("HTTP $code")
        } catch (e: IOException) {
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
            // A service call for an entity that does not exist still answers 200 with an empty
            // change list, so the helpers are checked explicitly — otherwise a typo in an entity id
            // would look like a successful publish forever.
            val current = entityState(settings.sleepEntity)
                ?: return@withContext Result.Failure("${settings.sleepEntity} does not exist in Home Assistant")

            val booleanCall = callService(
                "input_boolean",
                if (asleep) "turn_on" else "turn_off",
                "\"entity_id\":\"${settings.sleepEntity}\"",
            )
            if (booleanCall !is HttpResult.Ok) {
                return@withContext Result.Failure(booleanCall.describe())
            }
            if (asleep && sinceUtcMs != null) {
                callService(
                    "input_datetime",
                    "set_datetime",
                    "\"entity_id\":\"${settings.sinceEntity}\",\"datetime\":\"${stamp(sinceUtcMs)}\"",
                )
            }
            callService(
                "input_number",
                "set_value",
                "\"entity_id\":\"${settings.minutesEntity}\",\"value\":$minutes",
            )

            val expected = if (asleep) "on" else "off"
            val updated = entityState(settings.sleepEntity)
            if (updated != expected) {
                Result.Failure("${settings.sleepEntity} stayed $current, expected $expected")
            } else {
                Result.Success
            }
        } catch (e: IOException) {
            Result.Failure(e.message ?: e.javaClass.simpleName)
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
        val connection = open("/api/services/$domain/$service")
        return try {
            val payload = "{$body}".toByteArray()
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
                Log.w(TAG, "HA $domain.$service answered $code: ${text.take(200)}")
                HttpResult.Error(code, text)
            }
        } catch (e: IOException) {
            Log.w(TAG, "HA $domain.$service failed", e)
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

    private companion object {
        const val TAG = "HomeAssistant"
        val JSON = Json { ignoreUnknownKeys = true }
        const val CONNECT_TIMEOUT_MS = 8_000
        const val READ_TIMEOUT_MS = 8_000
    }
}

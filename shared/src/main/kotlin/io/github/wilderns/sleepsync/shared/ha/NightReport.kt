package io.github.wilderns.sleepsync.shared.ha

import io.github.wilderns.sleepsync.shared.SleepSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * The four per-night values the phone keeps in Home Assistant for the last finished night.
 *
 * The night is reported as a whole: [SleepSession.asleepStartUtcMs] is the first moment sleep was
 * detected and [SleepSession.asleepEndUtcMs] the last one, so the span runs from falling asleep to
 * finally waking up and a wake-up inside it does not split it. [SleepSession.asleepMs] is the total
 * detected sleep of the same night, so the amount of wakefulness inside the span is not counted as
 * sleep. All four are written through the states API, next to the live boolean/helpers, because the
 * phone owns both facts (the finished session is delivered to it over the BLE bridge).
 */
object NightReport {

    const val NIGHT_ENTITY = "sensor.watch_sleep_night"
    const val FELL_ASLEEP_ENTITY = "sensor.watch_sleep_fell_asleep"
    const val WOKE_UP_ENTITY = "sensor.watch_sleep_woke_up"
    const val TOTAL_ENTITY = "sensor.watch_sleep_total"

    /** Entity id, its state and the attributes as Home Assistant receives them. */
    data class Sensor(val entityId: String, val state: String, val attributes: Map<String, String>)

    /**
     * Values for one night. [zone] only decides how the clock reads: Home Assistant stores the
     * timestamps with their offset, so the phone and Home Assistant agree on the moment.
     */
    fun sensors(session: SleepSession, zone: TimeZone = TimeZone.getDefault()): List<Sensor> {
        val startMs = session.asleepStartUtcMs ?: session.startUtcMs
        val endMs = session.asleepEndUtcMs ?: session.endUtcMs
        val minutes = (session.asleepMs / 60_000.0).roundToInt()
        val clock = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply { timeZone = zone }
        val startIso = iso.format(Date(startMs))
        val endIso = iso.format(Date(endMs))
        return listOf(
            Sensor(
                NIGHT_ENTITY,
                "${clock.format(Date(startMs))} – ${clock.format(Date(endMs))}",
                linkedMapOf(
                    "friendly_name" to "Watch sleep night",
                    "start" to startIso,
                    "end" to endIso,
                    "source" to SOURCE,
                ),
            ),
            Sensor(
                FELL_ASLEEP_ENTITY,
                startIso,
                linkedMapOf(
                    "friendly_name" to "Watch sleep fell asleep",
                    "device_class" to "timestamp",
                ),
            ),
            Sensor(
                WOKE_UP_ENTITY,
                endIso,
                linkedMapOf(
                    "friendly_name" to "Watch sleep woke up",
                    "device_class" to "timestamp",
                ),
            ),
            Sensor(
                TOTAL_ENTITY,
                minutes.toString(),
                linkedMapOf(
                    "friendly_name" to "Watch sleep total",
                    "unit_of_measurement" to "min",
                    "device_class" to "duration",
                ),
            ),
        )
    }

    /** Stable identity of what was last written, so the same night is not posted on every wake-up. */
    fun signature(session: SleepSession): String =
        "${session.sessionId}:${session.asleepStartUtcMs ?: 0L}:${session.asleepEndUtcMs ?: 0L}:${session.asleepMs}"

    private const val SOURCE = "TicWatch sleep helper"
}

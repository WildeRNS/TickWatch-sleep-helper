package io.github.wilderns.sleepsync.shared.ha

import io.github.wilderns.sleepsync.shared.SleepSession
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * The last finished night as three Home Assistant helpers, so the values survive a Home Assistant
 * restart: `input_datetime` for the moment sleep started and the moment it ended, `input_number`
 * for the total detected sleep in minutes. Template sensors in Home Assistant read the helpers and
 * expose the four display values (`sensor.watch_sleep_night` and friends).
 *
 * The night is reported as a whole: [SleepSession.asleepStartUtcMs] is the first moment sleep was
 * detected and [SleepSession.asleepEndUtcMs] the last one, so the span runs from falling asleep to
 * finally waking up and a wake-up inside it does not split it. [SleepSession.asleepMs] is the total
 * detected sleep of the same night. The phone owns the session (it arrives over the BLE bridge).
 */
object NightReport {

    const val START_HELPER = "input_datetime.watch_sleep_night_start"
    const val END_HELPER = "input_datetime.watch_sleep_night_end"
    const val TOTAL_HELPER = "input_number.watch_sleep_night_total"

    /** What the app writes into the helpers; `input_datetime` takes a local `yyyy-MM-dd HH:mm:ss`. */
    data class Values(val startStamp: String, val endStamp: String, val minutes: Int)

    /** The night as the phone shows it, built from the helper states read back from Home Assistant. */
    data class Facts(val range: String?, val fellAsleep: String?, val wokeUp: String?, val totalMinutes: Int?)

    private const val STAMP_PATTERN = "yyyy-MM-dd HH:mm:ss"

    /**
     * Values for one night. [zone] only decides how the clock reads: the helpers hold local
     * timestamps without an offset, the same way Home Assistant shows them.
     */
    fun values(session: SleepSession, zone: TimeZone = TimeZone.getDefault()): Values {
        val startMs = session.asleepStartUtcMs ?: session.startUtcMs
        val endMs = session.asleepEndUtcMs ?: session.endUtcMs
        val minutes = (session.asleepMs / 60_000.0).roundToInt()
        val stamp = SimpleDateFormat(STAMP_PATTERN, Locale.US).apply { timeZone = zone }
        return Values(
            startStamp = stamp.format(Date(startMs)),
            endStamp = stamp.format(Date(endMs)),
            minutes = minutes,
        )
    }

    /**
     * Reads the three helper states (`2026-12-18 22:00:37`, `2026-12-19 07:06:37`, `545.0`) into
     * the display values. Returns null when none of them holds a real value yet.
     */
    fun fromHelpers(startRaw: String?, endRaw: String?, totalRaw: String?, zone: TimeZone = TimeZone.getDefault()): Facts? {
        val start = parseStamp(startRaw, zone)
        val end = parseStamp(endRaw, zone)
        val total = totalRaw?.toDoubleOrNull()?.toInt()
        if (start == null && end == null && total == null) return null
        val clock = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        return Facts(
            range = if (start != null && end != null) "${clock.format(start)} – ${clock.format(end)}" else null,
            fellAsleep = start?.let { clock.format(it) },
            wokeUp = end?.let { clock.format(it) },
            totalMinutes = total,
        )
    }

    /** Stable identity of what was last written, so the same night is not posted on every wake-up. */
    fun signature(session: SleepSession): String =
        "${session.sessionId}:${session.asleepStartUtcMs ?: 0L}:${session.asleepEndUtcMs ?: 0L}:${session.asleepMs}"

    private fun parseStamp(raw: String?, zone: TimeZone): Date? {
        if (raw.isNullOrBlank() || raw.equals("unknown", true) || raw.equals("unavailable", true)) return null
        return runCatching {
            SimpleDateFormat(STAMP_PATTERN, Locale.US).apply { timeZone = zone }.parse(raw)
        }.getOrNull()
    }
}

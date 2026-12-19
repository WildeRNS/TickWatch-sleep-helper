package io.github.wilderns.sleepsync.shared.ha

import io.github.wilderns.sleepsync.shared.SleepSession
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightReportTest {

    private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()

    /** The real night of 18→19 December: sleep 22:00:37, finally awake 07:06:37, one wake-up. */
    private val night = SleepSession(
        sessionId = "c982d4bc-f305-4dc6-99bf-3745f8c95e41",
        startUtcMs = at("2026-12-18T20:00:37Z"),
        endUtcMs = at("2026-12-19T05:09:29Z"),
        asleepStartUtcMs = at("2026-12-18T20:00:37Z"),
        asleepEndUtcMs = at("2026-12-19T05:06:37Z"),
        asleepMs = 32_700_000L,
        awakeMs = 180_000L,
        wakeCount = 1,
    )

    @Test
    fun `helpers get local timestamps, the form input_datetime takes`() {
        val kyiv = TimeZone.getTimeZone("Europe/Kyiv")
        val values = NightReport.values(night, kyiv)
        assertEquals("2026-12-18 22:00:37", values.startStamp)
        assertEquals("2026-12-19 07:06:37", values.endStamp)
        assertEquals(545, values.minutes)
    }

    @Test
    fun `total sleep is the detected asleep time of the night, not the span`() {
        val values = NightReport.values(night, TimeZone.getTimeZone("UTC"))
        // The span is 9 h 06 min (20:00:37 → 05:06:37), the wake-up inside it takes a minute off.
        assertEquals("2026-12-18 20:00:37", values.startStamp)
        assertEquals("2026-12-19 05:06:37", values.endStamp)
        assertEquals(9 * 60 + 5, values.minutes)
    }

    @Test
    fun `sessions without sleep detection fall back to the session bounds`() {
        val old = SleepSession(
            sessionId = "old",
            startUtcMs = at("2026-12-10T21:00:00Z"),
            endUtcMs = at("2026-12-11T04:30:00Z"),
            asleepMs = 0L,
        )
        val values = NightReport.values(old, TimeZone.getTimeZone("UTC"))
        assertEquals("2026-12-10 21:00:00", values.startStamp)
        assertEquals("2026-12-11 04:30:00", values.endStamp)
        assertEquals(0, values.minutes)
    }

    @Test
    fun `helper states read back as the night card shows them`() {
        val facts = NightReport.fromHelpers(
            startRaw = "2026-12-18 22:00:37",
            endRaw = "2026-12-19 07:06:37",
            totalRaw = "545.0",
        )
        assertEquals("22:00 – 07:06", facts?.range)
        assertEquals("22:00", facts?.fellAsleep)
        assertEquals("07:06", facts?.wokeUp)
        assertEquals(545, facts?.totalMinutes)
    }

    @Test
    fun `unset helpers read as nothing`() {
        assertNull(NightReport.fromHelpers("unknown", "unknown", "unknown"))
        assertNull(NightReport.fromHelpers(null, null, null))
        // A night that never confirmed sleep: start and end are set, the total is simply zero.
        val zero = NightReport.fromHelpers("2026-12-18 22:00:37", "2026-12-19 07:06:37", "0.0")
        assertEquals(0, zero?.totalMinutes)
        assertEquals("22:00 – 07:06", zero?.range)
    }

    @Test
    fun `the signature follows the night`() {
        assertEquals(NightReport.signature(night), NightReport.signature(night.copy()))
        assertTrue(NightReport.signature(night) != NightReport.signature(night.copy(asleepMs = night.asleepMs + 60_000L)))
    }
}

package io.github.wilderns.sleepsync.shared.ha

import io.github.wilderns.sleepsync.shared.SleepSession
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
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

    private fun sensor(session: SleepSession, entity: String, zone: TimeZone = TimeZone.getTimeZone("UTC")) =
        NightReport.sensors(session, zone).first { it.entityId == entity }

    @Test
    fun `the night is one span from falling asleep to finally waking up`() {
        val s = sensor(night, NightReport.NIGHT_ENTITY)
        assertEquals("20:00 – 05:06", s.state)
        assertEquals("2026-12-18T20:00:37Z", s.attributes["start"])
        assertEquals("2026-12-19T05:06:37Z", s.attributes["end"])
    }

    @Test
    fun `the same night reads in local time`() {
        val kyiv = TimeZone.getTimeZone("Europe/Kyiv")
        val nightSensor = sensor(night, NightReport.NIGHT_ENTITY, kyiv)
        val fell = sensor(night, NightReport.FELL_ASLEEP_ENTITY, kyiv)
        val woke = sensor(night, NightReport.WOKE_UP_ENTITY, kyiv)
        assertEquals("22:00 – 07:06", nightSensor.state)
        assertEquals("2026-12-18T22:00:37+02:00", nightSensor.attributes["start"])
        assertEquals("2026-12-18T22:00:37+02:00", fell.state)
        assertEquals("2026-12-19T07:06:37+02:00", woke.state)
        assertEquals("timestamp", fell.attributes["device_class"])
        assertEquals("timestamp", woke.attributes["device_class"])
    }

    @Test
    fun `total sleep is the detected asleep time of the night, not the span`() {
        val total = sensor(night, NightReport.TOTAL_ENTITY)
        assertEquals("545", total.state)
        assertEquals("min", total.attributes["unit_of_measurement"])
        assertEquals("duration", total.attributes["device_class"])
        // The span is 9 h 06 min, the wake-up inside it takes a few minutes off the total.
        assertEquals(9 * 60 + 5, total.state.toInt())
    }

    @Test
    fun `sessions without sleep detection fall back to the session bounds`() {
        val old = SleepSession(
            sessionId = "old",
            startUtcMs = at("2026-12-10T21:00:00Z"),
            endUtcMs = at("2026-12-11T04:30:00Z"),
            asleepMs = 0L,
        )
        val nightSensor = sensor(old, NightReport.NIGHT_ENTITY)
        assertEquals("21:00 – 04:30", nightSensor.state)
        assertEquals("0", sensor(old, NightReport.TOTAL_ENTITY).state)
    }

    @Test
    fun `all four sensors are written and the signature follows the night`() {
        val sensors = NightReport.sensors(night)
        assertEquals(
            listOf(
                NightReport.NIGHT_ENTITY,
                NightReport.FELL_ASLEEP_ENTITY,
                NightReport.WOKE_UP_ENTITY,
                NightReport.TOTAL_ENTITY,
            ),
            sensors.map { it.entityId },
        )
        assertTrue(sensors.all { it.attributes["friendly_name"]?.startsWith("Watch sleep") == true })
        assertEquals(NightReport.signature(night), NightReport.signature(night.copy()))
        assertTrue(NightReport.signature(night) != NightReport.signature(night.copy(asleepMs = night.asleepMs + 60_000L)))
    }
}

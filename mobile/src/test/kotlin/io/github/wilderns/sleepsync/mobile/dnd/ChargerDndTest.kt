package io.github.wilderns.sleepsync.mobile.dnd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ChargerDndTest {

    private val defaults = ChargerDnd.Settings(enabled = true)

    @Test
    fun `the default window is 22 30 to 07 30 and crosses midnight`() {
        assertEquals(22 * 60 + 30, ChargerDnd.Settings().startMinuteOfDay)
        assertEquals(7 * 60 + 30, ChargerDnd.Settings().endMinuteOfDay)
        assertEquals("22:30", ChargerDnd.Settings().startLabel)
        assertEquals("07:30", ChargerDnd.Settings().endLabel)
    }

    @Test
    fun `wanted only while charging inside the window with the switch on`() {
        assertTrue(ChargerDnd.wanted(defaults, charging = true, minuteOfDay = 22 * 60 + 30))
        assertTrue(ChargerDnd.wanted(defaults, charging = true, minuteOfDay = 0))
        assertTrue(ChargerDnd.wanted(defaults, charging = true, minuteOfDay = 7 * 60 + 29))

        // Edges: start is inclusive, end exclusive.
        assertFalse(ChargerDnd.wanted(defaults, charging = true, minuteOfDay = 22 * 60 + 29))
        assertFalse(ChargerDnd.wanted(defaults, charging = true, minuteOfDay = 7 * 60 + 30))

        // Not charging: the charger schedule is never the reason for DND.
        assertFalse(ChargerDnd.wanted(defaults, charging = false, minuteOfDay = 23 * 60))

        // Switch off: nothing.
        assertFalse(ChargerDnd.wanted(defaults.copy(enabled = false), charging = true, minuteOfDay = 23 * 60))
    }

    @Test
    fun `night end suppresses charger DND until the end of the morning window`() {
        // The wearer got up at 07:01 on 24 Dec; the 22:30-07:30 window ends at 07:30 that day.
        val endedAt = local(2026, Calendar.DECEMBER, 24, 7, 1)
        val windowEnd = ChargerDnd.windowEndAfter(endedAt, endMinuteOfDay = 7 * 60 + 30)
        assertEquals(local(2026, Calendar.DECEMBER, 24, 7, 30), windowEnd)

        // Putting the watch on the charger at 07:12 must not bring DND back.
        assertFalse(
            ChargerDnd.wanted(
                defaults,
                charging = true,
                minuteOfDay = 7 * 60 + 12,
                awakeUntilUtcMs = windowEnd,
                nowUtcMs = local(2026, Calendar.DECEMBER, 24, 7, 12),
            ),
        )
        // Once the window has ended, the suppression expired and the next window is evaluated fresh.
        assertTrue(
            ChargerDnd.wanted(
                defaults,
                charging = true,
                minuteOfDay = 22 * 60 + 30,
                awakeUntilUtcMs = windowEnd,
                nowUtcMs = local(2026, Calendar.DECEMBER, 24, 22, 30),
            ),
        )
    }

    @Test
    fun `an evening night end is suppressed until the next morning`() {
        // A stop at 22:45 (inside the evening window) must keep DND off until 07:30 tomorrow.
        val endedAt = local(2026, Calendar.DECEMBER, 24, 22, 45)
        val windowEnd = ChargerDnd.windowEndAfter(endedAt, endMinuteOfDay = 7 * 60 + 30)
        assertEquals(local(2026, Calendar.DECEMBER, 25, 7, 30), windowEnd)
        assertFalse(
            ChargerDnd.wanted(
                defaults,
                charging = true,
                minuteOfDay = 23 * 60,
                awakeUntilUtcMs = windowEnd,
                nowUtcMs = local(2026, Calendar.DECEMBER, 24, 23, 0),
            ),
        )
    }

    private fun local(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month, day, hour, minute, 0)
        }.timeInMillis
}

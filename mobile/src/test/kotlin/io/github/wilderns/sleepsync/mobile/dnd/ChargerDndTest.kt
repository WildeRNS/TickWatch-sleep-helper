package io.github.wilderns.sleepsync.mobile.dnd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}

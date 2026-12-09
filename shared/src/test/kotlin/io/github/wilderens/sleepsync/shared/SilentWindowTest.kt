package io.github.wilderens.sleepsync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The silent-mode window is a second, independent schedule: 21:00–09:00 by default. */
class SilentWindowTest {

    private fun at(hour: Int, minute: Int = 0) = hour * 60 + minute

    private val schedule = SleepSchedule(
        enabled = true,
        startMinuteOfDay = at(21),
        endMinuteOfDay = at(8),
        silentModeEnabled = true,
        silentStartMinuteOfDay = at(21),
        silentEndMinuteOfDay = at(9),
    )

    @Test
    fun `silent window spans the night`() {
        assertTrue(ScheduleWindow.isWithinSilent(schedule, at(21)))
        assertTrue(ScheduleWindow.isWithinSilent(schedule, at(23, 30)))
        assertTrue(ScheduleWindow.isWithinSilent(schedule, at(8, 30)))
    }

    @Test
    fun `silent window differs from the tracking window`() {
        // Tracking stopped at 08:00, the watch stays quiet until 09:00.
        assertFalse(ScheduleWindow.isWithin(schedule, at(8, 30)))
        assertTrue(ScheduleWindow.isWithinSilent(schedule, at(8, 30)))
    }

    @Test
    fun `silent window ends at its end time`() {
        assertFalse(ScheduleWindow.isWithinSilent(schedule, at(9)))
        assertFalse(ScheduleWindow.isWithinSilent(schedule, at(15)))
        assertFalse(ScheduleWindow.isWithinSilent(schedule, at(20, 59)))
    }

    @Test
    fun `minutes until silent window start and end`() {
        assertEquals(30, ScheduleWindow.minutesUntilSilentStart(schedule, at(20, 30)))
        assertEquals(0, ScheduleWindow.minutesUntilSilentStart(schedule, at(22)))
        assertEquals(9 * 60, ScheduleWindow.minutesUntilSilentEnd(schedule, at(0)))
        assertEquals(30, ScheduleWindow.minutesUntilSilentEnd(schedule, at(8, 30)))
        assertEquals(0, ScheduleWindow.minutesUntilSilentEnd(schedule, at(12)))
    }

    @Test
    fun `silent window fields default to disabled`() {
        val defaults = SleepSchedule()
        assertFalse(defaults.silentModeEnabled)
        assertEquals(at(21), defaults.silentStartMinuteOfDay)
        assertEquals(at(9), defaults.silentEndMinuteOfDay)
    }
}

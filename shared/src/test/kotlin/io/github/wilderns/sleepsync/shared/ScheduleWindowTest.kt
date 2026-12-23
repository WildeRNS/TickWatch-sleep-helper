package io.github.wilderns.sleepsync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleWindowTest {

    private fun at(hour: Int, minute: Int = 0) = hour * 60 + minute

    private val night = SleepSchedule(enabled = true, startMinuteOfDay = at(21), endMinuteOfDay = at(8))

    @Test
    fun `window across midnight is active in the evening`() {
        assertTrue(ScheduleWindow.isWithin(night, at(21)))
        assertTrue(ScheduleWindow.isWithin(night, at(23, 30)))
        assertTrue(ScheduleWindow.isWithin(night, at(0, 1)))
        assertTrue(ScheduleWindow.isWithin(night, at(7, 59)))
    }

    @Test
    fun `window across midnight is inactive during the day and exactly at its end`() {
        assertFalse(ScheduleWindow.isWithin(night, at(8)))
        assertFalse(ScheduleWindow.isWithin(night, at(12)))
        assertFalse(ScheduleWindow.isWithin(night, at(20, 59)))
    }

    @Test
    fun `regular daytime window`() {
        val day = SleepSchedule(startMinuteOfDay = at(13), endMinuteOfDay = at(15))
        assertFalse(ScheduleWindow.isWithin(day, at(12, 59)))
        assertTrue(ScheduleWindow.isWithin(day, at(13)))
        assertTrue(ScheduleWindow.isWithin(day, at(14, 30)))
        assertFalse(ScheduleWindow.isWithin(day, at(15)))
    }

    @Test
    fun `equal start and end mean a full day`() {
        val fullDay = SleepSchedule(startMinuteOfDay = at(0), endMinuteOfDay = at(0))
        assertTrue(ScheduleWindow.isWithin(fullDay, at(3)))
        assertTrue(ScheduleWindow.isWithin(fullDay, at(15)))
        assertEquals(
            "A full-day window must not schedule its STOP at its own start minute",
            MINUTES_PER_DAY,
            ScheduleWindow.minutesUntilWindowEnd(fullDay, at(0)),
        )
        assertEquals(
            MINUTES_PER_DAY,
            ScheduleWindow.minutesUntilSilentEnd(
                fullDay.copy(silentStartMinuteOfDay = at(0), silentEndMinuteOfDay = at(0)),
                at(0),
            ),
        )
    }

    @Test
    fun `minutes until the window starts`() {
        // 20:30 -> 21:00 is 30 minutes
        assertEquals(30, ScheduleWindow.minutesUntilWindowStart(night, at(20, 30)))
        // 19:00 -> 21:00 is 120 minutes
        assertEquals(120, ScheduleWindow.minutesUntilWindowStart(night, at(19)))
        // inside the window
        assertEquals(0, ScheduleWindow.minutesUntilWindowStart(night, at(23)))
    }

    @Test
    fun `minutes until the window ends`() {
        // 23:00 -> 08:00 is 9 hours
        assertEquals(9 * 60, ScheduleWindow.minutesUntilWindowEnd(night, at(23)))
        // 07:30 -> 08:00 is 30 minutes
        assertEquals(30, ScheduleWindow.minutesUntilWindowEnd(night, at(7, 30)))
        // outside the window
        assertEquals(0, ScheduleWindow.minutesUntilWindowEnd(night, at(12)))
    }

    @Test
    fun `time formatting`() {
        assertEquals("21:00", formatMinuteOfDay(at(21)))
        assertEquals("08:05", formatMinuteOfDay(at(8, 5)))
        assertEquals("00:00", formatMinuteOfDay(MINUTES_PER_DAY))
        assertEquals("23:59", formatMinuteOfDay(-1))
    }
}

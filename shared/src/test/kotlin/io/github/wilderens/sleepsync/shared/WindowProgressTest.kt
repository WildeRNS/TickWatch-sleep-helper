package io.github.wilderens.sleepsync.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class WindowProgressTest {

    private fun at(hour: Int, minute: Int = 0) = hour * 60 + minute

    private val night = SleepSchedule(startMinuteOfDay = at(21), endMinuteOfDay = at(8))

    @Test
    fun `minutes since the window started`() {
        assertEquals(90, ScheduleWindow.minutesSinceWindowStart(night, at(22, 30)))
        assertEquals(0, ScheduleWindow.minutesSinceWindowStart(night, at(21)))
        // after midnight the window has been running for more than three hours
        assertEquals(5 * 60, ScheduleWindow.minutesSinceWindowStart(night, at(2)))
    }

    @Test
    fun `outside the window the counter is zero`() {
        assertEquals(0, ScheduleWindow.minutesSinceWindowStart(night, at(12)))
        assertEquals(0, ScheduleWindow.minutesSinceWindowStart(night, at(8)))
    }
}

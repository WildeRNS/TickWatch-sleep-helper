package io.github.wilderens.sleepsync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleWindowTest {

    private fun at(hour: Int, minute: Int = 0) = hour * 60 + minute

    private val night = SleepSchedule(enabled = true, startMinuteOfDay = at(21), endMinuteOfDay = at(8))

    @Test
    fun `вікно через північ активне ввечері`() {
        assertTrue(ScheduleWindow.isWithin(night, at(21)))
        assertTrue(ScheduleWindow.isWithin(night, at(23, 30)))
        assertTrue(ScheduleWindow.isWithin(night, at(0, 1)))
        assertTrue(ScheduleWindow.isWithin(night, at(7, 59)))
    }

    @Test
    fun `вікно через північ неактивне вдень і рівно в кінці`() {
        assertFalse(ScheduleWindow.isWithin(night, at(8)))
        assertFalse(ScheduleWindow.isWithin(night, at(12)))
        assertFalse(ScheduleWindow.isWithin(night, at(20, 59)))
    }

    @Test
    fun `звичайне вікно вдень`() {
        val day = SleepSchedule(startMinuteOfDay = at(13), endMinuteOfDay = at(15))
        assertFalse(ScheduleWindow.isWithin(day, at(12, 59)))
        assertTrue(ScheduleWindow.isWithin(day, at(13)))
        assertTrue(ScheduleWindow.isWithin(day, at(14, 30)))
        assertFalse(ScheduleWindow.isWithin(day, at(15)))
    }

    @Test
    fun `однаковий початок і кінець це повна доба`() {
        val fullDay = SleepSchedule(startMinuteOfDay = at(0), endMinuteOfDay = at(0))
        assertTrue(ScheduleWindow.isWithin(fullDay, at(3)))
        assertTrue(ScheduleWindow.isWithin(fullDay, at(15)))
    }

    @Test
    fun `хвилини до початку вікна`() {
        // о 20:30 до 21:00 — 30 хвилин
        assertEquals(30, ScheduleWindow.minutesUntilWindowStart(night, at(20, 30)))
        // о 19:00 — 120 хвилин
        assertEquals(120, ScheduleWindow.minutesUntilWindowStart(night, at(19)))
        // усередині вікна — 0
        assertEquals(0, ScheduleWindow.minutesUntilWindowStart(night, at(23)))
    }

    @Test
    fun `хвилини до кінця вікна`() {
        // о 23:00 до 08:00 — 9 годин
        assertEquals(9 * 60, ScheduleWindow.minutesUntilWindowEnd(night, at(23)))
        // о 07:30 — 30 хвилин
        assertEquals(30, ScheduleWindow.minutesUntilWindowEnd(night, at(7, 30)))
        // поза вікном — 0
        assertEquals(0, ScheduleWindow.minutesUntilWindowEnd(night, at(12)))
    }

    @Test
    fun `форматування часу`() {
        assertEquals("21:00", formatMinuteOfDay(at(21)))
        assertEquals("08:05", formatMinuteOfDay(at(8, 5)))
        assertEquals("00:00", formatMinuteOfDay(MINUTES_PER_DAY))
        assertEquals("23:59", formatMinuteOfDay(-1))
    }
}

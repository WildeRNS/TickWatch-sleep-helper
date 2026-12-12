package io.github.wilderns.sleepsync.shared.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule that lets two devices keep one schedule without overwriting each other forever. */
class ScheduleStampTest {

    @Test
    fun `a newer edit wins`() {
        assertTrue(ScheduleStamp.shouldApply(localAtUtcMs = 100L, remoteAtUtcMs = 200L))
    }

    @Test
    fun `an older edit is ignored`() {
        assertFalse(ScheduleStamp.shouldApply(localAtUtcMs = 200L, remoteAtUtcMs = 100L))
    }

    @Test
    fun `equal stamps apply so a first sync converges`() {
        assertTrue(ScheduleStamp.shouldApply(localAtUtcMs = 0L, remoteAtUtcMs = 0L))
        assertTrue(ScheduleStamp.shouldApply(localAtUtcMs = 500L, remoteAtUtcMs = 500L))
    }

    @Test
    fun `a device that never edited still accepts the peer copy`() {
        assertTrue(ScheduleStamp.shouldApply(localAtUtcMs = 0L, remoteAtUtcMs = 1L))
    }
}

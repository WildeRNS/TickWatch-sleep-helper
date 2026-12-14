package io.github.wilderns.sleepsync.mobile.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/** The status line has to stay honest while the watch dozes between sessions. */
class BridgeStatusTest {

    @Test
    fun `a fresh unplugged reading is printed plainly`() {
        assertEquals(
            BatteryForm.PLAIN,
            BridgeStatus.batteryForm(linked = true, percent = 45, charging = false, ageMinutes = 0),
        )
    }

    @Test
    fun `charging wins only while the reading is fresh`() {
        assertEquals(
            BatteryForm.CHARGING,
            BridgeStatus.batteryForm(linked = true, percent = 45, charging = true, ageMinutes = 1),
        )
        assertEquals(
            BatteryForm.AGED,
            BridgeStatus.batteryForm(linked = true, percent = 45, charging = true, ageMinutes = 20),
        )
    }

    @Test
    fun `an old reading is marked with its time`() {
        assertEquals(
            BatteryForm.AGED,
            BridgeStatus.batteryForm(linked = true, percent = 45, charging = false, ageMinutes = 3),
        )
    }

    @Test
    fun `without a link the charge is not printed at all`() {
        assertEquals(
            BatteryForm.NO_LINK,
            BridgeStatus.batteryForm(linked = false, percent = 45, charging = false, ageMinutes = 0),
        )
    }

    @Test
    fun `a missing charge stays unknown`() {
        assertEquals(
            BatteryForm.UNKNOWN,
            BridgeStatus.batteryForm(linked = true, percent = null, charging = false, ageMinutes = 0),
        )
    }

    @Test
    fun `a lost link replaces the activity claim with the time it was heard`() {
        assertEquals(
            SleepForm.STALE,
            BridgeStatus.sleepForm(
                linked = false,
                sessionRunning = true,
                asleep = true,
                wakeCount = 2,
                ageMinutes = 12,
            ),
        )
    }

    @Test
    fun `a linked watch keeps showing what it is doing`() {
        assertEquals(
            SleepForm.ASLEEP_WOKE,
            BridgeStatus.sleepForm(linked = true, sessionRunning = true, asleep = true, wakeCount = 2, ageMinutes = 1),
        )
        assertEquals(
            SleepForm.ASLEEP,
            BridgeStatus.sleepForm(linked = true, sessionRunning = true, asleep = true, wakeCount = 0, ageMinutes = 1),
        )
        assertEquals(
            SleepForm.TRACKING,
            BridgeStatus.sleepForm(linked = true, sessionRunning = true, asleep = false, wakeCount = 0, ageMinutes = 1),
        )
        assertEquals(
            SleepForm.IDLE,
            BridgeStatus.sleepForm(linked = true, sessionRunning = false, asleep = false, wakeCount = 0, ageMinutes = 0),
        )
    }
}

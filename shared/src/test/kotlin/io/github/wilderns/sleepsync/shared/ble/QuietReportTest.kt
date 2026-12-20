package io.github.wilderns.sleepsync.shared.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietReportTest {

    @Test
    fun `while a night is tracked the watch reports its real DND`() {
        assertTrue(QuietReport.dndFromWatch(tracking = true, actualDnd = true))
        assertFalse(QuietReport.dndFromWatch(tracking = true, actualDnd = false))
    }

    @Test
    fun `a DND the watch made on its own is not reported outside a session`() {
        // The bedtime rule (22:00-07:00) or a leftover filter: this is what kept the phone in DND
        // long after getting up when the raw filter was reported.
        assertFalse(QuietReport.dndFromWatch(tracking = false, actualDnd = true))
        assertFalse(QuietReport.dndFromWatch(tracking = false, actualDnd = false))
    }

    @Test
    fun `the phone does not send back the DND it mirrored from the watch`() {
        assertFalse(QuietReport.phoneSendsQuiet(dnd = true, chargerHolds = false, mirroredFromWatch = true))
    }

    @Test
    fun `the phone does not send the DND the charger window holds`() {
        assertFalse(QuietReport.phoneSendsQuiet(dnd = true, chargerHolds = true, mirroredFromWatch = false))
    }

    @Test
    fun `the phone still sends a DND of its own`() {
        assertTrue(QuietReport.phoneSendsQuiet(dnd = true, chargerHolds = false, mirroredFromWatch = false))
    }

    @Test
    fun `a DND-off report is always sent`() {
        assertTrue(QuietReport.phoneSendsQuiet(dnd = false, chargerHolds = true, mirroredFromWatch = true))
    }
}

package io.github.wilderns.sleepsync.wear.sleep

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DndGateTest {

    private val onset = 1_000_000L
    private val minute = 60_000L

    @Test
    fun `DND is not armed on the first quiet minutes of a session`() {
        // 22:20 on 16 Dec: the detector had said asleep after ten quiet minutes while the wearer was
        // still awake, and DND followed at once.
        assertFalse(
            DndGate.shouldArmDnd(true, onset, 0L, onset + 10 * minute),
        )
        assertFalse(
            DndGate.shouldArmDnd(true, onset, 0L, onset + 29 * minute),
        )
    }

    @Test
    fun `DND is armed half an hour into a confirmed sleep with an idle phone`() {
        assertTrue(
            DndGate.shouldArmDnd(true, onset, 0L, onset + 30 * minute),
        )
        assertTrue(
            DndGate.shouldArmDnd(true, onset, onset - 60 * minute, onset + 45 * minute),
        )
    }

    @Test
    fun `a sleeping verdict without an onset never arms DND`() {
        assertFalse(
            DndGate.shouldArmDnd(true, null, 0L, onset + 60 * minute),
        )
        assertFalse(
            DndGate.shouldArmDnd(false, onset, 0L, onset + 60 * minute),
        )
    }

    @Test
    fun `a phone in use holds DND back`() {
        val now = onset + 60 * minute
        assertFalse(
            "used a minute ago",
            DndGate.shouldArmDnd(true, onset, now - minute, now),
        )
        assertFalse(
            "still inside the window",
            DndGate.shouldArmDnd(true, onset, now - 6 * minute, now),
        )
        assertTrue(
            "idle long enough",
            DndGate.shouldArmDnd(true, onset, now - 8 * minute, now),
        )
    }
}

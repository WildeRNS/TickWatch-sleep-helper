package io.github.wilderns.sleepsync.wear.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentModeStateMachineTest {

    private class FakeRinger(var mode: Int = SilentModeStateMachine.MODE_NORMAL) : RingerGateway {
        var calls = 0

        override val ringerMode: Int get() = mode

        override fun setRingerMode(mode: Int) {
            calls++
            this.mode = mode
        }
    }

    private class FakeStore : QuietStateStore {
        override var previousMode: Int? = null
    }

    private val ringer = FakeRinger()
    private val store = FakeStore()
    private val machine = SilentModeStateMachine(ringer, store)

    @Test
    fun `apply switches a ringing watch to vibrate and remembers the old mode`() {
        assertTrue(machine.apply())

        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
        assertTrue(machine.isApplied())
    }

    @Test
    fun `apply leaves an already quiet watch alone and claims nothing`() {
        ringer.mode = SilentModeStateMachine.MODE_VIBRATE

        assertFalse(machine.apply())

        assertEquals(0, ringer.calls)
        assertNull(store.previousMode)
        assertFalse(machine.isApplied())
    }

    @Test
    fun `an already silent watch is not turned into vibrate`() {
        ringer.mode = SilentModeStateMachine.MODE_SILENT

        assertFalse(machine.apply())
        assertEquals(SilentModeStateMachine.MODE_SILENT, ringer.mode)
    }

    @Test
    fun `restore returns the mode the user had before the window`() {
        machine.apply()

        machine.restore()

        assertEquals(SilentModeStateMachine.MODE_NORMAL, ringer.mode)
        assertFalse(machine.isApplied())
    }

    @Test
    fun `restore without apply does not touch the ringer`() {
        machine.restore()

        assertEquals(SilentModeStateMachine.MODE_NORMAL, ringer.mode)
        assertEquals(0, ringer.calls)
    }

    @Test
    fun `apply is idempotent`() {
        machine.apply()
        machine.apply()

        assertEquals(1, ringer.calls)
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
    }

    @Test
    fun `apply re-asserts vibrate when the ringer drifts back to normal`() {
        machine.apply()
        ringer.mode = SilentModeStateMachine.MODE_NORMAL

        assertTrue(machine.apply())

        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
        assertEquals(2, ringer.calls)
    }

    @Test
    fun `apply re-asserts vibrate when the ringer drifts to silent`() {
        machine.apply()
        ringer.mode = SilentModeStateMachine.MODE_SILENT

        assertTrue(machine.apply())

        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
        assertEquals(2, ringer.calls)
    }

    @Test
    fun `restore after restore does not reset a mode the user picked meanwhile`() {
        machine.apply()
        machine.restore()
        ringer.mode = SilentModeStateMachine.MODE_SILENT

        machine.restore()

        assertEquals(SilentModeStateMachine.MODE_SILENT, ringer.mode)
    }
}

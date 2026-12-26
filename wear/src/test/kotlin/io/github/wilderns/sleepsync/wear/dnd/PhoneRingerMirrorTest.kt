package io.github.wilderns.sleepsync.wear.dnd

import io.github.wilderns.sleepsync.wear.schedule.QuietStateStore
import io.github.wilderns.sleepsync.wear.schedule.RingerGateway
import io.github.wilderns.sleepsync.wear.schedule.SilentModeStateMachine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneRingerMirrorTest {

    private class FakeRinger(var mode: Int = SilentModeStateMachine.MODE_NORMAL) : RingerGateway {
        override val ringerMode: Int
            get() = mode

        override fun setRingerMode(mode: Int) {
            this.mode = mode
        }
    }

    private class MemoryStore(override var previousMode: Int? = null) : QuietStateStore

    @Test
    fun `a silent phone puts a normal watch into vibrate and normal restores it`() {
        val ringer = FakeRinger(SilentModeStateMachine.MODE_NORMAL)
        val store = MemoryStore()
        val machine = PhoneRingerStateMachine(ringer, store)

        assertTrue(machine.apply(SilentModeStateMachine.MODE_SILENT))
        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)

        assertTrue(machine.apply(SilentModeStateMachine.MODE_NORMAL))
        assertEquals(SilentModeStateMachine.MODE_NORMAL, ringer.mode)
        assertNull(store.previousMode)
    }

    @Test
    fun `phone vibrate also maps to watch vibrate`() {
        val ringer = FakeRinger(SilentModeStateMachine.MODE_NORMAL)
        val store = MemoryStore()
        val machine = PhoneRingerStateMachine(ringer, store)

        assertTrue(machine.apply(SilentModeStateMachine.MODE_VIBRATE))
        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertFalse("Already vibrate must not claim ownership", machine.apply(SilentModeStateMachine.MODE_VIBRATE))
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
    }

    @Test
    fun `a watch already in vibrate remembers normal so the phone leaving quiet restores it`() {
        val ringer = FakeRinger(SilentModeStateMachine.MODE_VIBRATE)
        val store = MemoryStore()
        val machine = PhoneRingerStateMachine(ringer, store)

        assertFalse("Already vibrate: nothing to change", machine.apply(SilentModeStateMachine.MODE_SILENT))
        assertEquals(SilentModeStateMachine.MODE_NORMAL, store.previousMode)
        assertTrue(machine.apply(SilentModeStateMachine.MODE_NORMAL))
        assertEquals(SilentModeStateMachine.MODE_NORMAL, ringer.mode)
    }

    @Test
    fun `restoring returns the mode the watch had before the phone went silent`() {
        val ringer = FakeRinger(SilentModeStateMachine.MODE_SILENT)
        val store = MemoryStore()
        val machine = PhoneRingerStateMachine(ringer, store)

        assertTrue(machine.apply(SilentModeStateMachine.MODE_SILENT))
        assertEquals(SilentModeStateMachine.MODE_VIBRATE, ringer.mode)
        assertEquals(SilentModeStateMachine.MODE_SILENT, store.previousMode)

        assertTrue(machine.apply(SilentModeStateMachine.MODE_NORMAL))
        assertEquals(SilentModeStateMachine.MODE_SILENT, ringer.mode)
    }
}

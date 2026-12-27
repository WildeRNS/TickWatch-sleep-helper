package io.github.wilderns.sleepsync.shared.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietReportTest {

    @Test
    fun `a sleeping night reports the DND the session owns`() {
        assertTrue(
            QuietReport.dndFromWatch(tracking = true, asleep = true, ownDnd = true),
        )
    }

    @Test
    fun `the watch does not report a DND it does not own`() {
        // The bedtime rule (22:00-07:00), the phone's mirrored schedule or a manual switch: none of
        // them is the session's sleep DND, so the phone never mirrors them back.
        assertFalse(QuietReport.dndFromWatch(tracking = true, asleep = true, ownDnd = false))
        assertFalse(QuietReport.dndFromWatch(tracking = true, asleep = false, ownDnd = false))
    }

    @Test
    fun `an awake or ended night reports DND off even if the filter is still on`() {
        // The 22 Dec morning: awake with a still body while the filter still said DND; reporting it
        // kept the phone in DND until the session stopped at 07:55.
        assertFalse(QuietReport.dndFromWatch(tracking = true, asleep = false, ownDnd = true))
        assertFalse(QuietReport.dndFromWatch(tracking = false, asleep = true, ownDnd = true))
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

    @Test
    fun `a watch DND turns the phone DND on and hands ownership to the bridge`() {
        val own = QuietReport.phoneOwnDnd(currentDnd = false, bridgeOwned = false, chargerHolds = false)
        assertFalse(own)
        assertTrue(QuietReport.phoneTargetDnd(watchDnd = true, chargerWanted = false, ownDnd = own))
        assertTrue(QuietReport.phoneBridgeOwnsDnd(watchDnd = true, chargerWanted = false, ownDnd = own))
    }

    @Test
    fun `the watch off releases a DND the bridge turned on`() {
        val own = QuietReport.phoneOwnDnd(currentDnd = true, bridgeOwned = true, chargerHolds = false)
        assertFalse(own)
        assertFalse(QuietReport.phoneTargetDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
        assertFalse(QuietReport.phoneBridgeOwnsDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
    }

    @Test
    fun `the watch off does not clear the phone's own DND`() {
        // The phone's manual DND or its own 23:00-07:00 "Під час сну" schedule: not ours to clear.
        val own = QuietReport.phoneOwnDnd(currentDnd = true, bridgeOwned = false, chargerHolds = false)
        assertTrue(own)
        assertTrue(QuietReport.phoneTargetDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
        assertFalse(QuietReport.phoneBridgeOwnsDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
    }

    @Test
    fun `the phone's own DND stays its own even while the watch also sleeps`() {
        val own = QuietReport.phoneOwnDnd(currentDnd = true, bridgeOwned = false, chargerHolds = false)
        assertTrue(own)
        assertTrue(QuietReport.phoneTargetDnd(watchDnd = true, chargerWanted = false, ownDnd = own))
        assertFalse(QuietReport.phoneBridgeOwnsDnd(watchDnd = true, chargerWanted = false, ownDnd = own))
    }

    @Test
    fun `a charger DND belongs to the bridge when the charger window ends`() {
        // While the charger window holds DND it is bridge-owned, so ending the window releases it
        // (or falls back to the watch mirror) instead of being mistaken for the phone's own DND.
        val own = QuietReport.phoneOwnDnd(currentDnd = true, bridgeOwned = true, chargerHolds = true)
        assertFalse(own)
        assertFalse(QuietReport.phoneTargetDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
        assertFalse(QuietReport.phoneBridgeOwnsDnd(watchDnd = false, chargerWanted = false, ownDnd = own))
    }

    @Test
    fun `a silent phone keeps its ringer when the watch reports the mapped vibrate`() {
        assertTrue(QuietReport.phoneRingerIsQuiet(QuietSnapshot.RINGER_SILENT))
        assertTrue(QuietReport.phoneRingerIsQuiet(QuietSnapshot.RINGER_VIBRATE))
        assertFalse(QuietReport.phoneRingerIsQuiet(2))
        assertEquals(
            QuietSnapshot.RINGER_SILENT,
            QuietReport.phoneRingerForWatch(
                phoneRinger = QuietSnapshot.RINGER_SILENT,
                watchRinger = QuietSnapshot.RINGER_VIBRATE,
            ),
        )
        assertEquals(
            2,
            QuietReport.phoneRingerForWatch(phoneRinger = 2, watchRinger = 2),
        )
    }

    @Test
    fun `a silent watch does not make a normal phone silent`() {
        assertEquals(
            QuietSnapshot.RINGER_VIBRATE,
            QuietReport.phoneRingerForWatch(
                phoneRinger = 2,
                watchRinger = QuietSnapshot.RINGER_SILENT,
            ),
        )
    }

    @Test
    fun `the bridge keeps ownership when a DND release leaves the filter on`() {
        // 27 Dec: phone ringer silent kept Android in DND after the watch off; dropping ownership
        // here made the next report look like the wearer's own DND.
        assertTrue(
            QuietReport.phoneBridgeOwnsDndAfter(
                watchDnd = false,
                chargerWanted = false,
                ownDnd = false,
                hadOwnership = true,
                dndAfter = true,
            ),
        )
        assertFalse(
            QuietReport.phoneBridgeOwnsDndAfter(
                watchDnd = false,
                chargerWanted = false,
                ownDnd = false,
                hadOwnership = true,
                dndAfter = false,
            ),
        )
    }

    @Test
    fun `DND off never travels with a silent ringer`() {
        // The state after getting up on 21 Dec: the watch gated DND off while the ringer was still
        // silent for a moment; Android turns silent back into DND, so the two sides cycled.
        assertEquals(
            QuietSnapshot(dnd = false, ringerMode = QuietSnapshot.RINGER_VIBRATE),
            QuietSnapshot(dnd = false, ringerMode = QuietSnapshot.RINGER_SILENT).normalized(),
        )
        assertEquals(
            QuietSnapshot(dnd = false, ringerMode = 2),
            QuietSnapshot(dnd = false, ringerMode = 2).normalized(),
        )
    }

    @Test
    fun `a silent ringer with DND on is a valid state`() {
        val quiet = QuietSnapshot(dnd = true, ringerMode = QuietSnapshot.RINGER_SILENT)
        assertEquals(quiet, quiet.normalized())
    }
}

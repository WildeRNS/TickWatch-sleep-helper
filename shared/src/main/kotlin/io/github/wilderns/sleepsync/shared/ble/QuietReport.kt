package io.github.wilderns.sleepsync.shared.ble

/**
 * Who is allowed to keep DND on across the bridge.
 *
 * The watch used to report whatever its interruption filter said and the phone mirrored that. But the
 * watch's own bedtime rule (22:00-07:00) turns DND on without any sleep session: its filter dropped at
 * 07:00 while the phone still held the DND it had mirrored and sent it back, the watch re-applied it
 * (Zen log 07:25, manual rule enabler = this app) and both devices sat in DND long after getting up.
 * The same loop returned on 22 Dec with the phone's own 23:00-07:00 schedule, a silent ringer and
 * an awake-but-still detector: the phone stayed in DND until the session ended at 07:55.
 *
 * So the bridge reports one thing only: the sleep DND this session owns, on a night that is actually
 * asleep. The watch's own scheduled night mode, the phone's scheduled night mode, a manual DND and a
 * half-awake still body are not reported to each other and cannot keep the other side silent.
 *  - while a night is tracked, asleep and the session's DND is armed (30 quiet minutes behind it),
 *    the watch reports DND on;
 *  - any other state reports DND off, so a mirrored DND is dropped at the wake-up instead of
 *    outliving the night;
 *  - the phone never sends its DND back to the watch when that DND is the one it mirrored from the
 *    watch, or when the charger window holds it;
 *  - the phone merges the watch's DND with its own: a DND the phone set by itself (manual or its own
 *    schedule) is never cleared by a watch "off", and only a DND the bridge asked for is released.
 */
object QuietReport {

    /** The DND flag the watch puts in its quiet report: only the session's own sleep DND. */
    fun dndFromWatch(tracking: Boolean, asleep: Boolean, ownDnd: Boolean): Boolean =
        tracking && asleep && ownDnd

    /** Whether the phone may send its quiet state to the watch at all. */
    fun phoneSendsQuiet(dnd: Boolean, chargerHolds: Boolean, mirroredFromWatch: Boolean): Boolean =
        !(dnd && (chargerHolds || mirroredFromWatch))

    /** Whether the current phone DND is the wearer's own (not mirrored, not the charger window). */
    fun phoneOwnDnd(currentDnd: Boolean, bridgeOwned: Boolean, chargerHolds: Boolean): Boolean =
        currentDnd && !bridgeOwned && !chargerHolds

    /** Whether the phone's ringer is a quiet mode the watch must show as vibrate. */
    fun phoneRingerIsQuiet(phoneRinger: Int): Boolean =
        phoneRinger == QuietSnapshot.RINGER_SILENT || phoneRinger == QuietSnapshot.RINGER_VIBRATE

    /**
     * The phone's ringer after the watch reports its own back. A silent phone stays silent: the
     * watch shows silent as vibrate, and that mapped vibrate must not raise the phone's own choice.
     * A silent watch must never make the phone silent: that raised DND on the phone through
     * `ringerModeExternal` (22:50, 27 Dec) and left it there after the night.
     */
    fun phoneRingerForWatch(phoneRinger: Int, watchRinger: Int): Int = when {
        phoneRinger == QuietSnapshot.RINGER_SILENT -> phoneRinger
        watchRinger == QuietSnapshot.RINGER_SILENT -> QuietSnapshot.RINGER_VIBRATE
        else -> watchRinger
    }

    /**
     * The phone's DND after a watch quiet report: the watch's mirror, the charger window, or a DND
     * the phone holds by itself. A phone DND that is neither bridge-owned nor charger-held is the
     * wearer's own (manual switch or the phone's own night schedule) and is left alone.
     */
    fun phoneTargetDnd(
        watchDnd: Boolean,
        chargerWanted: Boolean,
        ownDnd: Boolean,
    ): Boolean = watchDnd || chargerWanted || ownDnd

    /** Ownership of the phone DND after the target was applied: only a bridge-requested DND is ours. */
    fun phoneBridgeOwnsDnd(watchDnd: Boolean, chargerWanted: Boolean, ownDnd: Boolean): Boolean =
        !ownDnd && (watchDnd || chargerWanted)

    /**
     * Ownership after an apply that tried to release DND. If the filter is still on (Android turned
     * a silent ringer back into DND) and the bridge owned it before, keep ownership so the session
     * end can retry; dropping it here made the next watch report look like the wearer's own DND.
     */
    fun phoneBridgeOwnsDndAfter(
        watchDnd: Boolean,
        chargerWanted: Boolean,
        ownDnd: Boolean,
        hadOwnership: Boolean,
        dndAfter: Boolean,
    ): Boolean = phoneBridgeOwnsDnd(watchDnd, chargerWanted, ownDnd) || (hadOwnership && !ownDnd && dndAfter)
}

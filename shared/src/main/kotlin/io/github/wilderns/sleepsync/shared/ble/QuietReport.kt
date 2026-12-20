package io.github.wilderns.sleepsync.shared.ble

/**
 * Who is allowed to keep DND on across the bridge.
 *
 * The watch used to report whatever its interruption filter said and the phone mirrored that. But the
 * watch's own bedtime rule (22:00-07:00) turns DND on without any sleep session: its filter dropped at
 * 07:00 while the phone still held the DND it had mirrored and sent it back, the watch re-applied it
 * (Zen log 07:25, manual rule enabler = this app) and both devices sat in DND long after getting up.
 *
 * So the night owns the DND:
 *  - while a night is tracked the watch reports its DND as it is (any DND during sleep is sleep DND);
 *  - outside a session the watch reports DND off: a stale or system-made filter is not sleep DND and
 *    the phone drops the mirrored DND as soon as it hears that;
 *  - the phone never sends its DND back to the watch when that DND is the one it mirrored from the
 *    watch, or when the charger window holds it.
 */
object QuietReport {

    /**
     * The DND flag the watch puts in its quiet report: DND is sleep DND only while a night is
     * tracked. Outside a session the watch's own bedtime rule or a leftover filter is silence for the
     * phone, which then drops the DND it mirrored. (A manual phone DND is the phone's own business:
     * the phone merges "watch mirror", "charger window" and its own filter and does not clear a DND
     * it set by hand when the watch says off.)
     */
    fun dndFromWatch(tracking: Boolean, actualDnd: Boolean): Boolean = tracking && actualDnd

    /** Whether the phone may send its quiet state to the watch at all. */
    fun phoneSendsQuiet(dnd: Boolean, chargerHolds: Boolean, mirroredFromWatch: Boolean): Boolean =
        !(dnd && (chargerHolds || mirroredFromWatch))
}

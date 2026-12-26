package io.github.wilderns.sleepsync.shared.ble

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.util.Log

/** DND and ringer as one value, because Wear OS and the phone expose the same two pieces of state. */
data class QuietSnapshot(val dnd: Boolean, val ringerMode: Int) {

    fun sameAs(other: QuietSnapshot?): Boolean = other != null && other.dnd == dnd && other.ringerMode == ringerMode

    /**
     * The state Android can actually hold.
     *
     * Setting the ringer to silent from an app makes the system turn DND on (ZenModeHelper
     * `onSetRingerModeExternal`), and switching DND off while the ringer is silent restores the
     * previous ringer. So "DND off, ringer silent" does not exist: sending it made the phone turn
     * DND on from the silent ringer, report that back, and the two sides rewrote the filter and the
     * ringer several times a second after getting up (07:08:35, 21 Dec). DND off always travels with
     * a non-silent ringer; priority DND with any ringer is stable.
     */
    fun normalized(): QuietSnapshot =
        if (!dnd && ringerMode == RINGER_SILENT) copy(ringerMode = RINGER_VIBRATE) else this

    companion object {
        /** AudioManager.RINGER_MODE_SILENT / RINGER_MODE_VIBRATE as plain values, so tests need no framework. */
        const val RINGER_SILENT = 0
        const val RINGER_VIBRATE = 1
    }
}

/**
 * Reads and writes the quiet state on either side of the bridge.
 *
 * Both directions need the same three calls, so they live here: read the interruption filter, read the
 * ringer mode, apply a remote value. Applying DND needs notification-policy access, which the user
 * grants once (`adb shell cmd notification allow_dnd <package>` on Wear OS, the same app screen on the
 * phone); applying a ringer mode needs the same access for SILENT/VIBRATE.
 */
object QuietControl {

    private const val TAG = "QuietControl"

    fun read(context: Context): QuietSnapshot? {
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return null
        val audio = context.getSystemService(AudioManager::class.java) ?: return null
        val dnd = notifications.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        return QuietSnapshot(dnd = dnd, ringerMode = audio.ringerMode)
    }

    /** @return true when the value actually changed, so the caller can decide about re-broadcasting. */
    fun apply(context: Context, target: QuietSnapshot, coerceSilent: Boolean = true): Boolean {
        var changed = false
        val first = read(context) ?: return false
        val wanted = if (coerceSilent) target.normalized() else target
        if (wanted != target) {
            Log.i(TAG, "Coerced $target to $wanted: Android cannot hold DND off with a silent ringer")
        }

        // The ringer goes first. On the phone, changing the ringer mode from the outside re-derives
        // the implicit DND state: on 18 Dec the phone dropped a DND that was already on
        // ("set_zen_mode: off, ringerModeExternal") right after the watch's ringer was applied, and
        // the filter write that came before it was silently discarded. So the filter is written
        // last, against a fresh read taken after the ringer move.
        if (first.ringerMode != wanted.ringerMode) {
            val audio = context.getSystemService(AudioManager::class.java)
            if (audio != null) {
                runCatching {
                    audio.ringerMode = wanted.ringerMode
                    changed = true
                }.onFailure { Log.w(TAG, "Cannot change the ringer mode", it) }
            }
        }

        val current = read(context) ?: return changed
        if (current.dnd != wanted.dnd) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (notifications != null && notifications.isNotificationPolicyAccessGranted) {
                runCatching {
                    notifications.setInterruptionFilter(
                        if (wanted.dnd) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL,
                    )
                    changed = true
                }.onFailure { Log.w(TAG, "Cannot change the interruption filter", it) }
            } else {
                Log.w(TAG, "No notification-policy access, DND stays ${current.dnd}")
            }
        }
        return changed
    }
}

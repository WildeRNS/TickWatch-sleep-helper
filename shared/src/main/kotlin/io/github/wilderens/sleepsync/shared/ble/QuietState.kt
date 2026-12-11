package io.github.wilderens.sleepsync.shared.ble

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.util.Log

/** DND and ringer as one value, because Wear OS and the phone expose the same two pieces of state. */
data class QuietSnapshot(val dnd: Boolean, val ringerMode: Int) {

    fun sameAs(other: QuietSnapshot?): Boolean = other != null && other.dnd == dnd && other.ringerMode == ringerMode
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
    fun apply(context: Context, target: QuietSnapshot): Boolean {
        var changed = false
        val current = read(context)
        if (current == null) return false

        if (current.dnd != target.dnd) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (notifications != null && notifications.isNotificationPolicyAccessGranted) {
                runCatching {
                    notifications.setInterruptionFilter(
                        if (target.dnd) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL,
                    )
                    changed = true
                }.onFailure { Log.w(TAG, "Cannot change the interruption filter", it) }
            } else {
                Log.w(TAG, "No notification-policy access, DND stays ${current.dnd}")
            }
        }

        if (current.ringerMode != target.ringerMode) {
            val audio = context.getSystemService(AudioManager::class.java)
            if (audio != null) {
                runCatching {
                    audio.ringerMode = target.ringerMode
                    changed = true
                }.onFailure { Log.w(TAG, "Cannot change the ringer mode", it) }
            }
        }
        return changed
    }
}

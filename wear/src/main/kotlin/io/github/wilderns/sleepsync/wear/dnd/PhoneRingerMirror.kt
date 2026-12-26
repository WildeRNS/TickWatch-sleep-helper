package io.github.wilderns.sleepsync.wear.dnd

import android.content.Context
import android.media.AudioManager
import android.util.Log
import io.github.wilderns.sleepsync.wear.schedule.QuietStateStore
import io.github.wilderns.sleepsync.wear.schedule.RingerGateway
import io.github.wilderns.sleepsync.wear.schedule.SilentModeController
import io.github.wilderns.sleepsync.wear.schedule.SilentModeStateMachine

/**
 * Maps the phone's ringer onto the watch: a silent (or vibrate) phone makes the watch vibrate,
 * and a normal phone returns the watch to normal.
 *
 * The mapping does not touch DND and is independent of the sleep session. It stays out of the way
 * while the watch's own silent-mode schedule owns the ringer (see [SilentModeController]).
 */
class PhoneRingerStateMachine(
    private val ringer: RingerGateway,
    private val store: QuietStateStore,
) {

    /** @return true when this call changed the ringer mode. */
    fun apply(phoneRinger: Int): Boolean {
        if (phoneRingerIsQuiet(phoneRinger)) {
            if (ringer.ringerMode == SilentModeStateMachine.MODE_VIBRATE) {
                // Already vibrate (for example mirrored from the phone before this build):
                // remember normal so the phone leaving quiet returns the watch to normal.
                if (store.previousMode == null) store.previousMode = SilentModeStateMachine.MODE_NORMAL
                return false
            }
            val hadPrevious = store.previousMode != null
            val previous = store.previousMode ?: ringer.ringerMode
            if (!hadPrevious) store.previousMode = previous
            ringer.setRingerMode(SilentModeStateMachine.MODE_VIBRATE)
            if (ringer.ringerMode != SilentModeStateMachine.MODE_VIBRATE) {
                if (!hadPrevious) store.previousMode = null
                return false
            }
            return true
        }
        val previous = store.previousMode ?: return false
        store.previousMode = null
        if (ringer.ringerMode == SilentModeStateMachine.MODE_VIBRATE) {
            ringer.setRingerMode(previous)
        }
        return true
    }

    private fun phoneRingerIsQuiet(phoneRinger: Int): Boolean =
        phoneRinger == SilentModeStateMachine.MODE_SILENT ||
            phoneRinger == SilentModeStateMachine.MODE_VIBRATE
}

/** Android side of [PhoneRingerStateMachine], with the previous mode persisted across restarts. */
class PhoneRingerMirror(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    private val ringer = object : RingerGateway {
        override val ringerMode: Int
            get() = audioManager?.ringerMode ?: SilentModeStateMachine.MODE_NORMAL

        override fun setRingerMode(mode: Int) {
            audioManager?.ringerMode = mode
        }
    }

    private val store = object : QuietStateStore {
        override var previousMode: Int?
            get() = if (prefs.contains(KEY_PREVIOUS_MODE)) prefs.getInt(KEY_PREVIOUS_MODE, -1) else null
            set(value) {
                if (value == null) prefs.edit().remove(KEY_PREVIOUS_MODE).apply()
                else prefs.edit().putInt(KEY_PREVIOUS_MODE, value).apply()
            }
    }

    private val machine = PhoneRingerStateMachine(ringer, store)

    fun apply(phoneRinger: Int): Boolean {
        prefs.edit().putInt(KEY_LAST_PHONE_RINGER, phoneRinger).apply()
        if (SilentModeController(appContext).isApplied()) {
            Log.i(TAG, "Phone ringer $phoneRinger ignored: the watch's own silent schedule owns the ringer")
            return false
        }
        return runCatching { machine.apply(phoneRinger) }
            .onFailure { Log.e(TAG, "Failed to mirror the phone ringer $phoneRinger", it) }
            .getOrDefault(false)
            .also { changed -> Log.i(TAG, "Phone ringer $phoneRinger -> watch changed=$changed now=${ringer.ringerMode}") }
    }

    /** Re-applies the last phone ringer once the watch's own silent window has ended. */
    fun reapply(): Boolean {
        val last = prefs.getInt(KEY_LAST_PHONE_RINGER, -1)
        if (last < 0) return false
        return apply(last)
    }

    private companion object {
        const val PREFS = "phone_ringer_mirror"
        const val KEY_PREVIOUS_MODE = "previous_mode"
        const val KEY_LAST_PHONE_RINGER = "last_phone_ringer"
        const val TAG = "PhoneRingerMirror"
    }
}

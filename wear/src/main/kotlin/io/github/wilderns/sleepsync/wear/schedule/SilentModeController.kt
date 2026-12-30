package io.github.wilderns.sleepsync.wear.schedule

import android.content.Context
import android.media.AudioManager
import android.util.Log

/** Ringer control narrowed to what the app needs, so the state machine below can be unit-tested. */
interface RingerGateway {
    val ringerMode: Int
    fun setRingerMode(mode: Int)
}

/** Remembers the ringer mode that was active before this app went quiet; null means "not applied". */
interface QuietStateStore {
    var previousMode: Int?
}

/**
 * Decides when the watch should be quiet, without touching Android APIs.
 *
 * The app only ever claims ownership of the ringer when it actually changed it: if the watch is
 * already in vibrate or silent mode, [apply] reports false and nothing is remembered, so the
 * user's own choice is never overwritten at the end of the window.
 */
class SilentModeStateMachine(
    private val ringer: RingerGateway,
    private val store: QuietStateStore,
) {

    fun isApplied(): Boolean = store.previousMode != null

    /** Switches to vibrate. Returns true when the ringer is quiet because of this app. */
    fun apply(): Boolean {
        if (isApplied()) {
            if (ringer.ringerMode == MODE_VIBRATE) return true
            // The app still owns this window, but something else moved the ringer
            // (system bedtime, a manual change, or a missed restore on an earlier day).
            // Re-assert the window instead of silently leaving the watch unquiet.
            ringer.setRingerMode(MODE_VIBRATE)
            return ringer.ringerMode == MODE_VIBRATE
        }
        val previous = ringer.ringerMode
        if (previous == MODE_VIBRATE || previous == MODE_SILENT) return false
        ringer.setRingerMode(MODE_VIBRATE)
        if (ringer.ringerMode != MODE_VIBRATE) return false
        store.previousMode = previous
        return true
    }

    /** Restores the mode saved by [apply]. Safe to call repeatedly. */
    fun restore() {
        val previous = store.previousMode ?: return
        store.previousMode = null
        ringer.setRingerMode(previous)
    }

    companion object {
        // Same values as AudioManager.RINGER_MODE_*, repeated here so the tests stay JVM-only.
        const val MODE_SILENT = 0
        const val MODE_VIBRATE = 1
        const val MODE_NORMAL = 2
    }
}

/**
 * Switches the watch to vibrate mode inside the silent-mode window and restores the ringer mode
 * that was active before it.
 *
 * The window is independent of sleep detection: it is a plain schedule the user sets, so it also
 * covers the evening before sleep starts.
 */
class SilentModeController(context: Context) {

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
                if (value == null) {
                    prefs.edit().remove(KEY_PREVIOUS_MODE).apply()
                } else {
                    prefs.edit().putInt(KEY_PREVIOUS_MODE, value).apply()
                }
            }
    }

    private val machine = SilentModeStateMachine(ringer, store)

    fun isApplied(): Boolean = machine.isApplied()

    fun apply(): Boolean = runCatching { machine.apply() }.getOrElse {
        Log.e(TAG, "Failed to switch to vibrate mode", it)
        false
    }.also { applied -> Log.i(TAG, "Vibrate mode active=$applied") }

    fun restore() {
        runCatching { machine.restore() }.onFailure { Log.e(TAG, "Failed to restore ringer mode", it) }
        Log.i(TAG, "Ringer mode restore requested, applied=${machine.isApplied()}")
    }

    private companion object {
        const val PREFS = "sleep_silent"
        const val KEY_PREVIOUS_MODE = "previous_mode"
        const val TAG = "SilentModeController"
    }
}

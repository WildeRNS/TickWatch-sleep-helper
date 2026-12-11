package io.github.wilderns.sleepsync.shared.ble

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * "Sync silent / DND modes between the watch and the phone" — one switch, two devices.
 *
 * The flag is stored on both sides and mirrored over the bridge ([BridgeMessage.Settings]), so the
 * switch shows the same value wherever it is opened. When it is off, neither side sends its quiet
 * state nor applies the other side's: whatever is already applied stays as it is — the bridge must not
 * flip a mode behind the user's back just because the switch moved.
 *
 * The flag is deliberately not tied to sleep tracking: sleep state and finished nights always cross
 * the bridge, the switch only covers DND/ringer.
 */
object QuietSync {

    private const val PREFS = "bridge_settings"
    private const val KEY_ENABLED = "quiet_sync"
    private const val KEY_AT = "quiet_sync_at"

    /** Current value, observed by both UIs; [load] fills it from disk at process start. */
    val enabled = MutableStateFlow(true)

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** When the value last changed here or, after [applyRemote], on the other side. */
    @Volatile
    private var resolvedAt = 0L

    /** Reads the stored value into [enabled]; call once per process before showing the switch. */
    fun load(context: Context) {
        val stored = prefs(context)
        enabled.value = stored.getBoolean(KEY_ENABLED, true)
        resolvedAt = stored.getLong(KEY_AT, 0L)
    }

    /** When the value last changed, on either side; travels with [BridgeMessage.Settings]. */
    fun changedAt(): Long = resolvedAt

    /** Stores a new value locally; the caller is responsible for telling the other device. */
    fun store(context: Context, value: Boolean) {
        val at = System.currentTimeMillis()
        prefs(context).edit().putBoolean(KEY_ENABLED, value).putLong(KEY_AT, at).apply()
        enabled.value = value
        resolvedAt = at
    }

    /**
     * Applies a value that arrived from the other device, without echoing it back.
     *
     * Two switches in the same minute leave two messages racing through a lossy link, so the older one
     * is dropped: otherwise pressing the switch here can be undone by a value the other side queued
     * before it heard about the press.
     */
    fun applyRemote(context: Context, value: Boolean, atUtcMs: Long): Boolean {
        // 0 means the other side never changed the value on purpose (default or an old install), so a
        // value the user actually pressed here wins over it.
        if (atUtcMs == 0L && resolvedAt > 0L) return false
        if (atUtcMs in 1 until resolvedAt) return false
        prefs(context).edit().putBoolean(KEY_ENABLED, value).putLong(KEY_AT, atUtcMs).apply()
        enabled.value = value
        resolvedAt = atUtcMs
        return true
    }
}

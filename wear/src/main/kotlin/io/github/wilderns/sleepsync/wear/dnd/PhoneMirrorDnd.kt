package io.github.wilderns.sleepsync.wear.dnd

import android.content.Context
import io.github.wilderns.sleepsync.shared.ble.QuietControl
import io.github.wilderns.sleepsync.shared.ble.QuietSnapshot

/**
 * A DND the watch holds only because the phone asked for it.
 *
 * The bridge mirrors the phone's DND (its manual switch or its own 23:00-07:00 "Під час сну"
 * schedule) onto the watch. That mirror owns nothing on the watch: when it outlives the phone's
 * DND — or the morning starts — it must be released, because a DND nobody asked for on this side is
 * what kept the watch silent after getting up. The watch's own bedtime schedule and a manual DND
 * are not marked here and are never cleared by the phone's "off".
 */
object PhoneMirrorDnd {

    private const val PREFS = "phone_mirror_dnd"
    private const val KEY_OWNED = "owned"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isOwned(context: Context): Boolean = prefs(context).getBoolean(KEY_OWNED, false)

    fun mark(context: Context, owned: Boolean) {
        prefs(context).edit().putBoolean(KEY_OWNED, owned).apply()
    }

    /** Clears a phone-mirrored DND at the end of a night; returns true when the filter changed. */
    fun release(context: Context): Boolean {
        if (!isOwned(context)) return false
        mark(context, false)
        val current = QuietControl.read(context) ?: return false
        if (!current.dnd) return false
        return QuietControl.apply(context, QuietSnapshot(dnd = false, ringerMode = current.ringerMode))
    }
}

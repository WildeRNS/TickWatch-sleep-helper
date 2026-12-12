package io.github.wilderns.sleepsync.shared.ble

import android.content.Context

/**
 * When the wearer last edited the schedule on this device.
 *
 * Both devices keep their own copy and send it on every connect. Without a timestamp the two copies
 * would overwrite each other in a loop; with it the newer edit simply wins and the older one is
 * ignored, so a change made while the other side was away still lands correctly later.
 */
object ScheduleStamp {

    private const val PREFS = "bridge_settings"
    private const val KEY_AT = "schedule_at"

    fun changedAt(context: Context): Long =
        prefs(context).getLong(KEY_AT, 0L)

    /**
     * Whether a schedule from the peer should replace the local one.
     *
     * Equal stamps apply, so a first sync (both sides have 0) still converges; an older edit is ignored,
     * which is what stops two devices from bouncing each other's copy back and forth.
     */
    fun shouldApply(localAtUtcMs: Long, remoteAtUtcMs: Long): Boolean = remoteAtUtcMs >= localAtUtcMs

    fun mark(context: Context, atUtcMs: Long) {
        prefs(context).edit().putLong(KEY_AT, atUtcMs).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

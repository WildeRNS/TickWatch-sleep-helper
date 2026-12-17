package io.github.wilderns.sleepsync.wear.sleep

/**
 * Decides when the watch's DND may follow the night.
 *
 * The detector confirms sleep after ten quiet minutes, and lying in bed reading on the phone looks
 * exactly the same to an accelerometer. On the night of 16→17 Dec that put DND on at 22:20 while the
 * wearer was still awake, so DND is armed only when sleep has been confirmed for half an hour without
 * a waking in between, and never while the phone says it is in use.
 */
object DndGate {

    /** Confirmed sleep needed before DND goes on, counted from the detector's sleep onset. */
    const val SLEEP_BEFORE_DND_MS = 30 * 60_000L

    /**
     * Quiet needed after the last "phone in use" report. Longer than the watch's five-minute
     * heartbeat, because the phone only learns of a heartbeat by answering it.
     */
    const val PHONE_IDLE_BEFORE_DND_MS = 7 * 60_000L

    /**
     * @param asleep the detector's verdict right now.
     * @param asleepSinceUtcMs onset of the current sleep stretch, null when unknown.
     * @param phoneUsedAtUtcMs last time the phone reported its screen on, 0 when never heard.
     * @param nowUtcMs current wall clock.
     */
    fun shouldArmDnd(
        asleep: Boolean,
        asleepSinceUtcMs: Long?,
        phoneUsedAtUtcMs: Long,
        nowUtcMs: Long,
    ): Boolean {
        if (!asleep || asleepSinceUtcMs == null) return false
        if (nowUtcMs - asleepSinceUtcMs < SLEEP_BEFORE_DND_MS) return false
        // Zero means "no news from the phone": a missing report must never hold the night off.
        if (phoneUsedAtUtcMs > 0 && nowUtcMs - phoneUsedAtUtcMs < PHONE_IDLE_BEFORE_DND_MS) return false
        return true
    }
}

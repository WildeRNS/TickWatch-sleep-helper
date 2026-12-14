package io.github.wilderns.sleepsync.mobile.ble

/**
 * Picks which phrasing the notification status line uses.
 *
 * A watch that dozes publishes rarely, so a value can be perfectly correct and half an hour old at
 * the same time, and the line used to present both cases identically. Keeping the decision here
 * (rather than inside the foreground service) makes it testable without an Android device.
 */
enum class BatteryForm { NO_LINK, UNKNOWN, AGED, CHARGING, PLAIN }

enum class SleepForm { STALE, ASLEEP_WOKE, ASLEEP, TRACKING, IDLE }

object BridgeStatus {

    /** Older than this, a reading is printed with the time it was taken. */
    const val STALE_MINUTES = 3

    fun batteryForm(linked: Boolean, percent: Int?, charging: Boolean, ageMinutes: Int): BatteryForm = when {
        !linked -> BatteryForm.NO_LINK
        percent == null -> BatteryForm.UNKNOWN
        ageMinutes >= STALE_MINUTES -> BatteryForm.AGED
        charging -> BatteryForm.CHARGING
        else -> BatteryForm.PLAIN
    }

    /**
     * The activity claim is stale in exactly the same way as the charge: with the link down, the last
     * thing the phone heard may be a session that no longer exists. Saying when it was heard is honest
     * and does not hide the word "tracking" behind a value the wearer cannot see.
     */
    fun sleepForm(
        linked: Boolean,
        sessionRunning: Boolean,
        asleep: Boolean,
        wakeCount: Int,
        ageMinutes: Int,
    ): SleepForm = when {
        !linked && ageMinutes >= STALE_MINUTES -> SleepForm.STALE
        asleep && wakeCount > 0 -> SleepForm.ASLEEP_WOKE
        asleep -> SleepForm.ASLEEP
        sessionRunning -> SleepForm.TRACKING
        else -> SleepForm.IDLE
    }
}

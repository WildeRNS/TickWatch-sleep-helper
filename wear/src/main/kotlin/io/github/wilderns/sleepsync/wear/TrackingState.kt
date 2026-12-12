package io.github.wilderns.sleepsync.wear

import io.github.wilderns.sleepsync.shared.SleepSchedule
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Tracking and schedule state shared by the service and the UI (single process on the watch).
 *
 * [status] is empty until something happens; the UI falls back to its own "ready" string so the
 * text stays localised.
 */
object TrackingState {
    val running = MutableStateFlow(false)
    val startedAtMs = MutableStateFlow<Long?>(null)
    val motionSamples = MutableStateFlow(0)
    val pulseSamples = MutableStateFlow(0)
    val status = MutableStateFlow("")
    val lastSyncMs = MutableStateFlow<Long?>(null)
    val pendingSessions = MutableStateFlow(0)

    /** Mirror of the schedule for the UI; the source of truth is [io.github.wilderns.sleepsync.wear.schedule.SleepScheduleStore]. */
    val schedule = MutableStateFlow(SleepSchedule())
    val charging = MutableStateFlow(false)
    val nextRunMs = MutableStateFlow<Long?>(null)
    val dndActive = MutableStateFlow(false)
    val silentModeActive = MutableStateFlow(false)

    /** Live verdict of the sleep detector, mirrored for the UI. */
    val asleep = MutableStateFlow(false)

    /** Last live state published to the phone; the bridge re-sends it after a reconnect. */
    val liveBridgeState = MutableStateFlow<BridgeMessage.State?>(null)

    /** Last Home Assistant publish, shown on the watch so a silent failure is still visible. */
    val haStatus = MutableStateFlow<String?>(null)
}

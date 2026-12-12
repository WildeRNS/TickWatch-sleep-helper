package io.github.wilderns.sleepsync.wear.schedule

import android.content.Context
import android.util.Log
import io.github.wilderns.sleepsync.shared.SleepSchedule
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.ScheduleStamp
import io.github.wilderns.sleepsync.wear.ble.BleBridgeServer
import io.github.wilderns.sleepsync.wear.sync.ScheduleSync

/**
 * Single entry point for schedule changes on the watch: persist, recompute the alarms, show it in
 * the UI and push it to the phone.
 */
class ScheduleCoordinator(context: Context) {

    private val TAG = "ScheduleCoordinator"

    private val appContext = context.applicationContext
    private val store = SleepScheduleStore(appContext)

    fun current(): SleepSchedule = store.load()

    fun apply(schedule: SleepSchedule) {
        store.save(schedule)
        SleepScheduler(appContext).applyCurrentState()
    }

    suspend fun publish(schedule: SleepSchedule = current()) {
        // This is only ever called for a local edit, so it is the moment that deserves the stamp: the
        // phone compares it with its own and keeps the newer window.
        val at = System.currentTimeMillis()
        ScheduleStamp.mark(appContext, at)
        runCatching {
            BleBridgeServer.get(appContext).send(
                BridgeMessage.Schedule(schedule = schedule, atUtcMs = at, origin = BridgeMessage.ORIGIN_WATCH),
            )
        }.onFailure { Log.w(TAG, "Cannot send the schedule over the bridge", it) }
        ScheduleSync(appContext).publish(schedule)
    }
}

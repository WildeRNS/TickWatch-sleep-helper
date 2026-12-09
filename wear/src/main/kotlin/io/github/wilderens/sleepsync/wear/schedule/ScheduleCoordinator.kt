package io.github.wilderens.sleepsync.wear.schedule

import android.content.Context
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.wear.sync.ScheduleSync

/**
 * Single entry point for schedule changes on the watch: persist, recompute the alarms, show it in
 * the UI and push it to the phone.
 */
class ScheduleCoordinator(context: Context) {

    private val appContext = context.applicationContext
    private val store = SleepScheduleStore(appContext)

    fun current(): SleepSchedule = store.load()

    fun apply(schedule: SleepSchedule) {
        store.save(schedule)
        SleepScheduler(appContext).applyCurrentState()
    }

    suspend fun publish(schedule: SleepSchedule = current()) {
        ScheduleSync(appContext).publish(schedule)
    }
}

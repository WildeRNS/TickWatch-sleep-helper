package com.hermes.sleepsync.wear.schedule

import android.content.Context
import com.hermes.sleepsync.shared.SleepSchedule
import com.hermes.sleepsync.wear.sync.ScheduleSync

/**
 * Єдина точка зміни розкладу на годиннику: зберегти, перерахувати будильники,
 * показати в UI і надіслати телефону.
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

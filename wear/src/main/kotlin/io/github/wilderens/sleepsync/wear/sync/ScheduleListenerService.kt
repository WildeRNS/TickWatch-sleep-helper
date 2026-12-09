package io.github.wilderens.sleepsync.wear.sync

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_REQUEST_PATH
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_SET_PATH
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.wear.schedule.ScheduleCoordinator
import io.github.wilderens.sleepsync.wear.schedule.SleepScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** Приймає зміни розкладу з телефона і відповідає актуальним станом. */
class ScheduleListenerService : WearableListenerService() {

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onMessageReceived(event: MessageEvent) {
        val coordinator = ScheduleCoordinator(applicationContext)
        when (event.path) {
            SLEEP_SCHEDULE_SET_PATH -> {
                val updated = runCatching {
                    json.decodeFromString(SleepSchedule.serializer(), String(event.data, Charsets.UTF_8))
                }.getOrElse {
                    Log.e(TAG, "Некоректний розклад з ${event.sourceNodeId}", it)
                    return
                }
                Log.i(TAG, "Отримано розклад з телефона: $updated")
                coordinator.apply(updated)
                scope.launch { coordinator.publish(updated) }
            }

            SLEEP_SCHEDULE_REQUEST_PATH -> {
                Log.i(TAG, "Телефон просить розклад")
                SleepScheduler(applicationContext).applyCurrentState()
                scope.launch { coordinator.publish() }
            }
        }
    }

    private companion object {
        const val TAG = "ScheduleListener"
    }
}

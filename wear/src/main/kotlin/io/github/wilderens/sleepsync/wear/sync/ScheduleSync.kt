package io.github.wilderens.sleepsync.wear.sync

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_STATE_PATH
import io.github.wilderens.sleepsync.shared.SleepSchedule
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json

/** Publishes the current schedule to the phone. The watch is the source of truth. */
class ScheduleSync(private val context: Context) {

    private val json = Json { encodeDefaults = true }

    suspend fun publish(schedule: SleepSchedule) {
        val payload = json.encodeToString(SleepSchedule.serializer(), schedule).toByteArray()
        try {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            if (nodes.isEmpty()) {
                Log.i(TAG, "No connected nodes — the schedule stays local")
                return
            }
            nodes.forEach { node ->
                val result = Wearable.getMessageClient(context)
                    .sendMessage(node.id, SLEEP_SCHEDULE_STATE_PATH, payload)
                    .await()
                Log.i(TAG, "Schedule sent to ${node.displayName}: $result")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to send the schedule", t)
        }
    }

    private companion object {
        const val TAG = "ScheduleSync"
    }
}

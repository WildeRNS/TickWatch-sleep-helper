package io.github.wilderens.sleepsync.wear.sync

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.wilderens.sleepsync.shared.LiveSleepState
import io.github.wilderens.sleepsync.shared.SLEEP_STATE_PATH
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json

/**
 * Pushes the current tracking state to the phone.
 *
 * This is deliberately best effort and fire-and-forget: a missing phone must never delay detection
 * or keep the service awake. The next transition simply carries the newer state.
 */
class LiveStateSender(private val context: Context) {

    private val json = Json { encodeDefaults = true }

    suspend fun send(state: LiveSleepState): Boolean {
        val payload = json.encodeToString(LiveSleepState.serializer(), state).toByteArray()
        return try {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            if (nodes.isEmpty()) {
                Log.d(TAG, "No connected nodes, live state not delivered")
                return false
            }
            for (node in nodes) {
                Wearable.getMessageClient(context)
                    .sendMessage(node.id, SLEEP_STATE_PATH, payload)
                    .await()
            }
            Log.i(TAG, "Live state sent: ${state.sessionRunning}/${state.asleep}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to send live state", t)
            false
        }
    }

    private companion object {
        const val TAG = "LiveStateSender"
    }
}

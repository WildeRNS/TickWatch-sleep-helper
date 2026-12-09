package io.github.wilderens.sleepsync.wear.sync

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.wilderens.sleepsync.shared.SLEEP_SESSION_PATH
import io.github.wilderens.sleepsync.shared.SleepSession
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json

/**
 * Delivers a finished sleep session to the phone over the Wearable Data Layer (MessageClient).
 *
 * If the phone is not connected right now the session stays in the queue on the watch and is retried
 * later, so data is not lost.
 */
class SleepSender(private val context: Context) {

    private val json = Json { encodeDefaults = true }

    suspend fun send(session: SleepSession): Boolean {
        val payload = json.encodeToString(SleepSession.serializer(), session).toByteArray()
        return try {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            if (nodes.isEmpty()) {
                Log.w(TAG, "No connected nodes, session ${session.sessionId} stays queued")
                return false
            }
            var delivered = false
            for (node in nodes) {
                val result = Wearable.getMessageClient(context)
                    .sendMessage(node.id, SLEEP_SESSION_PATH, payload)
                    .await()
                Log.i(TAG, "Session ${session.sessionId} sent to ${node.displayName}: $result")
                delivered = true
            }
            delivered
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to send session ${session.sessionId}", t)
            false
        }
    }

    private companion object {
        const val TAG = "SleepSender"
    }
}

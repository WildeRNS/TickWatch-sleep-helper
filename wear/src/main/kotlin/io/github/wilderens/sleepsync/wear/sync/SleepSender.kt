package io.github.wilderens.sleepsync.wear.sync

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Wearable
import io.github.wilderens.sleepsync.shared.SLEEP_SESSION_PATH
import io.github.wilderens.sleepsync.shared.SleepSession
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json

/**
 * Відправка готової сесії сну на телефон через Wearable Data Layer (MessageClient).
 *
 * Якщо телефон зараз не підключений, сесія лишається в черзі на годиннику
 * і повторюється наступного разу — дані не втрачаються.
 */
class SleepSender(private val context: Context) {

    private val json = Json { encodeDefaults = true }

    suspend fun send(session: SleepSession): Boolean {
        val payload = json.encodeToString(SleepSession.serializer(), session).toByteArray()
        return try {
            val nodes = Wearable.getNodeClient(context).connectedNodes.await()
            if (nodes.isEmpty()) {
                Log.w(TAG, "Немає підключених вузлів, сесія ${session.sessionId} у черзі")
                return false
            }
            var delivered = false
            for (node in nodes) {
                val result = Wearable.getMessageClient(context)
                    .sendMessage(node.id, SLEEP_SESSION_PATH, payload)
                    .await()
                Log.i(TAG, "Сесію ${session.sessionId} надіслано на ${node.displayName}: $result")
                delivered = true
            }
            delivered
        } catch (t: Throwable) {
            Log.e(TAG, "Не вдалося надіслати сесію ${session.sessionId}", t)
            false
        }
    }

    private companion object {
        const val TAG = "SleepSender"
    }
}

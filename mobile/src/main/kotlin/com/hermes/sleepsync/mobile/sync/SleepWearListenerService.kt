package com.hermes.sleepsync.mobile.sync

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.hermes.sleepsync.mobile.data.SleepRepository
import com.hermes.sleepsync.shared.SLEEP_SESSION_PATH
import com.hermes.sleepsync.shared.SleepSession
import kotlinx.serialization.json.Json

/**
 * Приймає сесії сну з годинника через Wearable Data Layer.
 *
 * Сервіс системний: Android сам піднімає його на повідомлення, навіть коли застосунок закритий.
 */
class SleepWearListenerService : WearableListenerService() {

    private val json = Json { ignoreUnknownKeys = true }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != SLEEP_SESSION_PATH) {
            Log.d(TAG, "Ігнорую шлях ${event.path}")
            return
        }
        runCatching {
            json.decodeFromString(SleepSession.serializer(), String(event.data, Charsets.UTF_8))
        }.onSuccess { session ->
            SleepRepository.get(applicationContext).upsert(session)
            Log.i(TAG, "Отримано сесію ${session.sessionId} з ${event.sourceNodeId}")
        }.onFailure {
            Log.e(TAG, "Не вдалося розібрати сесію з ${event.sourceNodeId}", it)
        }
    }

    private companion object {
        const val TAG = "SleepWearListener"
    }
}

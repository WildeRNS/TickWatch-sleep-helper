package io.github.wilderens.sleepsync.mobile.sync

import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import io.github.wilderens.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderens.sleepsync.mobile.ha.HomeAssistantPublisher
import io.github.wilderens.sleepsync.mobile.data.SettingsRepository
import io.github.wilderens.sleepsync.mobile.data.SleepRepository
import io.github.wilderens.sleepsync.shared.LiveSleepState
import io.github.wilderens.sleepsync.shared.SLEEP_SCHEDULE_STATE_PATH
import io.github.wilderens.sleepsync.shared.SLEEP_STATE_PATH
import io.github.wilderens.sleepsync.shared.SLEEP_SESSION_PATH
import io.github.wilderens.sleepsync.shared.SleepSchedule
import io.github.wilderens.sleepsync.shared.SleepSession
import kotlinx.serialization.json.Json

/**
 * Receives data from the watch over the Wearable Data Layer: sleep sessions and schedule state.
 *
 * This is a system-bound service: Android starts it for an incoming message even when the app is
 * closed.
 */
class SleepWearListenerService : WearableListenerService() {

    private val json = Json { ignoreUnknownKeys = true }

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            SLEEP_SESSION_PATH -> handleSession(event)
            SLEEP_SCHEDULE_STATE_PATH -> handleSchedule(event)
            SLEEP_STATE_PATH -> handleState(event)
            else -> Log.d(TAG, "Ignoring path ${event.path}")
        }
    }

    private fun handleSession(event: MessageEvent) {
        runCatching {
            json.decodeFromString(SleepSession.serializer(), String(event.data, Charsets.UTF_8))
        }.onSuccess { session ->
            SleepRepository.get(applicationContext).upsert(session)
            Log.i(TAG, "Session ${session.sessionId} received from ${event.sourceNodeId}")
        }.onFailure {
            Log.e(TAG, "Failed to parse a session from ${event.sourceNodeId}", it)
        }
    }

    private fun handleState(event: MessageEvent) {
        runCatching {
            json.decodeFromString(LiveSleepState.serializer(), String(event.data, Charsets.UTF_8))
        }.onSuccess { state ->
            LiveStateRepository.get(applicationContext).update(state)
            HomeAssistantPublisher.get(applicationContext).onState(state)
            Log.i(TAG, "Live state from ${event.sourceNodeId}: running=${state.sessionRunning} asleep=${state.asleep}")
        }.onFailure {
            Log.e(TAG, "Failed to parse a live state from ${event.sourceNodeId}", it)
        }
    }

    private fun handleSchedule(event: MessageEvent) {
        runCatching {
            json.decodeFromString(SleepSchedule.serializer(), String(event.data, Charsets.UTF_8))
        }.onSuccess { schedule ->
            SettingsRepository.get(applicationContext).onRemoteState(schedule)
            Log.i(TAG, "Schedule from the watch: $schedule")
        }.onFailure {
            Log.e(TAG, "Failed to parse a schedule from ${event.sourceNodeId}", it)
        }
    }

    private companion object {
        const val TAG = "SleepWearListener"
    }
}

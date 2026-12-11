package io.github.wilderens.sleepsync.mobile.ha

import android.content.Context
import android.util.Log
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantSettings
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantStore
import io.github.wilderens.sleepsync.shared.ha.PendingPublish
import io.github.wilderens.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderens.sleepsync.shared.LiveSleepState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Mirrors the watch sleep state into Home Assistant.
 *
 * Publishing runs from its own scope and not from the caller, so the Wear listener service can hand
 * over a state and be destroyed without losing the request. A failed publish is remembered and
 * retried on the next transition or the next time the app is opened — the queue of past nights stays
 * untouched by this, it is only about the live boolean.
 */
class HomeAssistantPublisher private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = HomeAssistantStore.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSignature: String? = null

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Start following the live state; safe to call more than once. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            LiveStateRepository.get(appContext).state.collect { publish(it) }
        }
    }

    /** Publish the current state regardless of whether it changed (used by the settings screen). */
    fun republish() {
        scope.launch { publish(LiveStateRepository.get(appContext).state.value, force = true) }
    }

    fun onState(state: LiveSleepState) {
        scope.launch { publish(state) }
    }

    private suspend fun publish(state: LiveSleepState?, force: Boolean = false) {
        val settings: HomeAssistantSettings = store.settings.value
        if (!settings.enabled || !settings.configured) return

        val asleep = state?.asleep == true
        val since = if (asleep) state?.asleepSinceUtcMs else null
        val minutes = if (asleep && since != null) ((System.currentTimeMillis() - since) / 60_000L).toInt() else 0

        // The boolean has to be written on every transition; the minute counter only every quarter of
        // an hour, otherwise every heartbeat would cost a Home Assistant write.
        val signature = "$asleep:${since ?: 0L}:${minutes / 15}"
        if (!force && signature == lastSignature) return

        when (val result = HomeAssistantClient(settings).publish(asleep, since, minutes)) {
            is HomeAssistantClient.Result.Success -> {
                lastSignature = signature
                store.setPending(null)
                Log.i(TAG, "Published to Home Assistant: asleep=$asleep minutes=$minutes")
            }
            is HomeAssistantClient.Result.Failure -> {
                store.setPending(PendingPublish(asleep, since, minutes))
                Log.w(TAG, "Publishing to Home Assistant failed: ${result.message}")
            }
        }
    }

    companion object {
        private const val TAG = "HomeAssistant"

        @Volatile
        private var instance: HomeAssistantPublisher? = null

        fun get(context: Context): HomeAssistantPublisher =
            instance ?: synchronized(this) {
                instance ?: HomeAssistantPublisher(context).also { instance = it }
            }
    }
}

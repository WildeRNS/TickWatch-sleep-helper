package io.github.wilderns.sleepsync.mobile.ha

import android.content.Context
import android.util.Log
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantSettings
import io.github.wilderns.sleepsync.shared.ha.HomeAssistantStore
import io.github.wilderns.sleepsync.shared.ha.PendingPublish
import io.github.wilderns.sleepsync.mobile.data.LiveStateRepository
import io.github.wilderns.sleepsync.mobile.data.SleepRepository
import io.github.wilderns.sleepsync.shared.LiveSleepState
import io.github.wilderns.sleepsync.shared.SleepSession
import io.github.wilderns.sleepsync.shared.ha.NightReport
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
 *
 * Alongside the live state it reports the last finished night (span, fell asleep, woke up, total
 * sleep) from the session the watch delivered over the bridge — four `sensor.*` states, see
 * [NightReport]. A failed night write is remembered by session id and retried on the next publish.
 */
class HomeAssistantPublisher private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = HomeAssistantStore.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSignature: String? = null

    @Volatile
    private var lastNightSignature: String? = store.nightSignature()

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Start following the live state; safe to call more than once. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            LiveStateRepository.get(appContext).state.collect { publish(it) }
        }
        // Home Assistant may have restarted and dropped the states-written sensors; the night is
        // rewritten on every process start rather than only when a new session arrives.
        scope.launch { SleepRepository.get(appContext).sessions.value.firstOrNull()?.let { publishNight(it, force = true) } }
    }

    /** Publish the current state regardless of whether it changed (used by the settings screen). */
    fun republish() {
        scope.launch {
            publish(LiveStateRepository.get(appContext).state.value, force = true)
            SleepRepository.get(appContext).sessions.value.firstOrNull()?.let { publishNight(it, force = true) }
        }
    }

    fun onState(state: LiveSleepState) {
        scope.launch { publish(state) }
    }

    /** A night just arrived from the watch: report its four summary values to Home Assistant. */
    fun onSession(session: SleepSession) {
        scope.launch { publishNight(session) }
    }

    /**
     * The last finished night as Home Assistant holds it: the span from falling asleep to finally
     * waking, when each of those happened, and the total detected sleep of that night.
     */
    private suspend fun publishNight(session: SleepSession, force: Boolean = false) {
        val settings = store.settings.value
        if (!settings.enabled || !settings.configured) return
        val signature = NightReport.signature(session)
        if (!force && signature == lastNightSignature) return

        when (val result = HomeAssistantClient(settings).publishNight(session)) {
            is HomeAssistantClient.Result.Success -> {
                lastNightSignature = signature
                store.setNightSignature(signature)
                store.setPendingNight(null)
                Log.i(TAG, "Published the night to Home Assistant: $signature")
            }
            is HomeAssistantClient.Result.Failure -> {
                store.setPendingNight(session.sessionId)
                Log.w(TAG, "Publishing the night to Home Assistant failed: ${result.message}")
            }
        }
    }

    /** Retry a night that failed to publish; called from [publish], which runs on every live change. */
    private suspend fun retryPendingNight() {
        val pending = store.pendingNight() ?: return
        val session = SleepRepository.get(appContext).sessions.value.firstOrNull { it.sessionId == pending }
        if (session == null) {
            // The night was deleted from the history; there is nothing left to report.
            store.setPendingNight(null)
        } else {
            publishNight(session, force = true)
        }
    }

    private suspend fun publish(state: LiveSleepState?, force: Boolean = false) {
        val settings: HomeAssistantSettings = store.settings.value
        if (!settings.enabled || !settings.configured) return
        retryPendingNight()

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

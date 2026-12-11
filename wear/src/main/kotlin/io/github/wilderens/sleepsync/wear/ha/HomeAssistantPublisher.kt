package io.github.wilderens.sleepsync.wear.ha

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantSettings
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantStore
import io.github.wilderens.sleepsync.shared.ha.PendingPublish
import io.github.wilderens.sleepsync.wear.TrackingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Reports sleep to Home Assistant straight from the watch.
 *
 * The watch has no Wear OS companion installed on the phone, so the Data Layer has no node to talk
 * to; going over Wi-Fi to Home Assistant removes both the companion and the phone from the path.
 * Wear OS drops Wi-Fi while idle, so a request is only made after asking for a Wi-Fi network
 * explicitly — otherwise the publish would silently wait until the watch felt like waking the radio.
 *
 * Nothing is lost when the radio is off: a state that fails to publish is kept as
 * [PendingPublish] and retried when a network appears, when the watch starts charging, when the app
 * is opened, on every service heartbeat and through a re-armed alarm. An app cannot switch the Wi-Fi
 * toggle back on, so the retry is what turns "Wi-Fi was off all night" into "the night arrived late"
 * instead of "the night is gone".
 */
class HomeAssistantPublisher private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = HomeAssistantStore.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSignature: String? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        startWatching()
    }

    /** Fire-and-forget: publishing survives the service being stopped after a session ends. */
    fun publish(asleep: Boolean, sinceUtcMs: Long?, minutes: Int, force: Boolean = false) {
        val settings = store.settings.value
        if (!settings.enabled || !settings.configured) return

        // The boolean is written on every transition; the minute counter only every quarter of an hour,
        // so a five-minute heartbeat does not turn into a Home Assistant request each time.
        val signature = "$asleep:${sinceUtcMs ?: 0L}:${minutes / 15}"
        if (!force && signature == lastSignature) return

        deliver(settings, PendingPublish(asleep, sinceUtcMs, minutes), signature)
    }

    /** Retry the pending state; safe (and cheap) to call from any component, any number of times. */
    fun flush() {
        val pending = store.pending() ?: return
        val settings = store.settings.value
        if (!settings.enabled || !settings.configured) return
        deliver(settings, pending, pending.signature)
    }

    private fun deliver(
        settings: HomeAssistantSettings,
        payload: PendingPublish,
        signature: String,
    ) {
        val settingsSnapshot = settings
        scope.launch {
            val result = withNetwork {
                HomeAssistantClient(settingsSnapshot).publish(payload.asleep, payload.sinceUtcMs, payload.minutes)
            }
            when (result) {
                is HomeAssistantClient.Result.Success -> {
                    lastSignature = signature
                    store.setPending(null)
                    store.setRetryCount(0)
                    cancelRetries()
                    TrackingState.haStatus.value = "asleep=${payload.asleep}"
                    Log.i(TAG, "Published: asleep=${payload.asleep} minutes=${payload.minutes}")
                }

                is HomeAssistantClient.Result.Failure -> {
                    store.setPending(payload)
                    TrackingState.haStatus.value = "error: ${result.message}"
                    Log.w(TAG, "Publish failed: ${result.message}")
                    scheduleRetry()
                }

                null -> {
                    store.setPending(payload)
                    TrackingState.haStatus.value = "no network"
                    Log.w(TAG, "Publish skipped: no Wi-Fi network in $WIFI_WAIT_MS ms")
                    scheduleRetry()
                }
            }
        }
    }

    /** Publish as soon as the watch has any network again, without waiting for an alarm. */
    fun startWatching() {
        if (networkCallback != null) return
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (store.pending() != null) {
                    Log.i(TAG, "Network available, retrying the pending state")
                    flush()
                }
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "Network callbacks unavailable", it) }
    }

    /** One alarm per pending state, re-armed after each failure; [MAX_RETRIES] stops a dead endpoint. */
    private fun scheduleRetry() {
        val attempt = store.retryCount() + 1
        if (attempt > MAX_RETRIES) {
            Log.w(TAG, "Giving up on the pending state after $MAX_RETRIES retries")
            store.setRetryCount(0)
            store.setPending(null)
            TrackingState.haStatus.value = "error: gave up after $MAX_RETRIES retries"
            return
        }
        store.setRetryCount(attempt)

        val manager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val delayMs = RETRY_INTERVAL_MS * attempt
        runCatching {
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                retryIntent(),
            )
        }.onFailure { Log.w(TAG, "Cannot schedule a retry", it) }
        Log.i(TAG, "Retry $attempt scheduled in ${delayMs / 60_000} min")
    }

    private fun cancelRetries() {
        val manager = appContext.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(retryIntent()) }
    }

    private fun retryIntent(): PendingIntent {
        val intent = Intent(appContext, HaRetryReceiver::class.java).setAction(ACTION_RETRY)
        return PendingIntent.getBroadcast(
            appContext,
            RETRY_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Run [block] once the process actually has a network, bringing Wi-Fi up when it is idle. */
    private suspend fun <T> withNetwork(block: suspend () -> T): T? {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return null
        if (hasInternet(manager)) return block()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        return withTimeoutOrNull(WIFI_WAIT_MS) {
            suspendCancellableCoroutine { continuation ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    private var resumed = false

                    override fun onAvailable(network: Network) {
                        if (resumed) return
                        resumed = true
                        continuation.resume(Unit)
                    }

                    override fun onUnavailable() {
                        if (resumed) return
                        resumed = true
                        continuation.resume(Unit)
                    }
                }
                continuation.invokeOnCancellation { manager.unregisterNetworkCallback(callback) }
                manager.requestNetwork(request, callback)
            }
            if (!hasInternet(manager)) return@withTimeoutOrNull null
            block()
        }
    }

    private fun hasInternet(manager: ConnectivityManager): Boolean {
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val TAG = "HomeAssistant"
        private const val WIFI_WAIT_MS = 25_000L
        private const val RETRY_INTERVAL_MS = 15 * 60_000L
        private const val MAX_RETRIES = 24
        private const val RETRY_REQUEST_CODE = 0x4A50
        const val ACTION_RETRY = "io.github.wilderens.sleepsync.wear.HA_RETRY"

        @Volatile
        private var instance: HomeAssistantPublisher? = null

        fun get(context: Context): HomeAssistantPublisher =
            instance ?: synchronized(this) {
                instance ?: HomeAssistantPublisher(context).also { instance = it }
            }
    }
}

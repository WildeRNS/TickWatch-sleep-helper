package io.github.wilderens.sleepsync.wear.ha

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantClient
import io.github.wilderens.sleepsync.shared.ha.HomeAssistantStore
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
 */
class HomeAssistantPublisher private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val store = HomeAssistantStore.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastSignature: String? = null

    /** Fire-and-forget: publishing survives the service being stopped after a session ends. */
    fun publish(asleep: Boolean, sinceUtcMs: Long?, minutes: Int, force: Boolean = false) {
        val settings = store.settings.value
        if (!settings.enabled || !settings.configured) return

        // The boolean is written on every transition; the minute counter only every quarter of an hour,
        // so a five-minute heartbeat does not turn into a Home Assistant request each time.
        val signature = "$asleep:${sinceUtcMs ?: 0L}:${minutes / 15}"
        if (!force && signature == lastSignature) return

        scope.launch {
            val result = withNetwork {
                HomeAssistantClient(settings).publish(asleep, sinceUtcMs, minutes)
            }
            when (result) {
                is HomeAssistantClient.Result.Success -> {
                    lastSignature = signature
                    store.setPending(null)
                    TrackingState.haStatus.value = "asleep=$asleep"
                    Log.i(TAG, "Published: asleep=$asleep minutes=$minutes")
                }
                is HomeAssistantClient.Result.Failure -> {
                    store.setPending(signature)
                    TrackingState.haStatus.value = "error: ${result.message}"
                    Log.w(TAG, "Publish failed: ${result.message}")
                }
                null -> {
                    TrackingState.haStatus.value = "no network"
                    Log.w(TAG, "Publish skipped: no Wi-Fi network in ${WIFI_WAIT_MS} ms")
                }
            }
        }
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

        @Volatile
        private var instance: HomeAssistantPublisher? = null

        fun get(context: Context): HomeAssistantPublisher =
            instance ?: synchronized(this) {
                instance ?: HomeAssistantPublisher(context).also { instance = it }
            }
    }
}

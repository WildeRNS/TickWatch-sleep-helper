package io.github.wilderns.sleepsync.wear.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.wilderns.sleepsync.shared.ble.BleFrames
import io.github.wilderns.sleepsync.shared.ble.BridgeOutbox
import io.github.wilderns.sleepsync.shared.ble.BleIds
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.wear.TrackingState
import java.util.UUID

/**
 * The watch half of the BLE bridge: a GATT peripheral the phone connects to.
 *
 * The watch never talks to the network itself — Wi-Fi is a toggle that cannot be assumed on, and an
 * app cannot switch it on anyway. Outbound messages are written to a persistent outbox first and only
 * removed once the phone acknowledges them, so a night survives a dead battery, a reboot or a walk out
 * of range.
 */
@SuppressLint("MissingPermission")
class BleBridgeServer private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val outbox = BridgeOutbox(prefs)

    @Volatile
    private var gattServer: BluetoothGattServer? = null

    @Volatile
    private var advertiser: BluetoothLeAdvertiser? = null

    @Volatile
    private var central: BluetoothDevice? = null

    /** Whether the advertiser is up right now, so the watchdog does not start it twice. */
    @Volatile
    private var advertising = false

    /** When advertising was last (re)started: the watchdog re-issues an advertisement gone stale. */
    @Volatile
    private var advertiseCalledAtMs = 0L

    /** Set from `onServiceAdded`: a server that never registered the service must be rebuilt. */
    @Volatile
    private var serviceAdded = false

    /** True between a connect and the phone subscribing to the notify characteristic. */
    @Volatile
    private var subscribed = false

    /** Connects that ended without a subscription. Three in a row means this side is broken. */
    @Volatile
    private var failedLinkups = 0

    /** When the GATT server was last opened, so a service that never registers can time out. */
    @Volatile
    private var openedAtMs = 0L

    @Volatile
    private var restartScheduled = false

    /** When a phone last subscribed: the only proof that this peripheral actually works. */
    @Volatile
    private var lastLinkupMs = 0L

    /** How long to wait for a subscription before rebuilding, doubling up to [MAX_LIVENESS_MS]. */
    @Volatile
    private var livenessMs = MIN_LIVENESS_MS

    private var stateReceiverRegistered = false

    /** Listens for Bluetooth being switched off and on, which invalidates the GATT server. */
    private val adapterStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)) {
                // A stack that has just come up is not ready to accept a GATT server: building one
                // three seconds after STATE_ON produced a server that registered its service and then
                // ignored every connect until Bluetooth was cycled again.
                android.bluetooth.BluetoothAdapter.STATE_ON -> restart("bluetooth is back", STACK_SETTLE_MS)
                android.bluetooth.BluetoothAdapter.STATE_OFF -> {
                    Log.w(TAG, "Bluetooth went off, the bridge is down until it returns")
                    stop()
                    // Keep the loop alive: if the STATE_ON broadcast never arrives (a busy stack
                    // can miss it), the watchdog still brings the bridge back on its own.
                    keepWatchdogTicking()
                }
            }
        }
    }

    @Volatile
    private var mtu = 23

    @Volatile
    private var listener: ((BridgeMessage) -> Unit)? = null

    /** True while the phone is subscribed; a refresh is pointless without one. */
    val hasPeer: Boolean
        get() = central != null

    /** Called whenever the phone subscribes again, so the current quiet state can be re-sent. */
    @Volatile
    var onPeerConnected: (() -> Unit)? = null

    private val reassembler = BleFrames.Reassembler()

    /** Message ids already pushed on the current connection; cleared whenever the phone drops. */
    private val sent = HashSet<Int>()

    /**
     * Frames waiting for the phone, sent one at a time by [pumpFrames].
     *
     * Several `notifyCharacteristicChanged` calls in a row lose frames on this phone/watch pair:
     * single-frame snapshots arrived, while a two-frame session sat unacknowledged in the outbox
     * and was flushed over and over. `onNotificationSent` is not called at all on this watch, so
     * pacing cannot wait for it; one frame per [FRAME_GAP_MS] is what the controller keeps.
     */
    private val frameQueue = ArrayDeque<ByteArray>()
    private var frameInFlight = false
    private var frameToken = 0
    /** Guards [frameQueue], [frameInFlight], [frameToken] and [sent] across main/BLE callback threads. */
    private val frameLock = Any()

    /** A fresh subscription is not ready to receive notifications for a moment; see [flushOnMain]. */
    private var subscribeReadyAtMs = 0L

    fun setListener(listener: ((BridgeMessage) -> Unit)?) {
        this.listener = listener
    }

    /** Opens the GATT server and starts advertising; safe to call more than once. */
    fun start() {
        // Scheduled first, unconditionally: an early return below (Bluetooth still off, a missing
        // permission, a failed open) used to leave no watchdog behind at all, so after one restart
        // the bridge could stay silent for good — nothing advertising, nothing left to retry it.
        keepWatchdogTicking()
        if (gattServer != null) {
            // Called to make sure the bridge is up while the server exists: the advertisement may
            // have been lost without any callback saying so.
            startAdvertising()
            return
        }
        if (!permitted(Manifest.permission.BLUETOOTH_CONNECT) || !permitted(Manifest.permission.BLUETOOTH_ADVERTISE)) {
            Log.w(TAG, "Bluetooth permissions missing, the bridge stays down")
            return
        }
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (manager == null || adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth is off, the bridge stays down")
            return
        }

        val service = BluetoothGattService(
            UUID.fromString(BleIds.SERVICE),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val toPhone = BluetoothGattCharacteristic(
            UUID.fromString(BleIds.TO_PHONE),
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        toPhone.addDescriptor(
            BluetoothGattDescriptor(
                CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        val toWatch = BluetoothGattCharacteristic(
            UUID.fromString(BleIds.TO_WATCH),
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        service.addCharacteristic(toPhone)
        service.addCharacteristic(toWatch)

        runCatching {
            val server = manager.openGattServer(appContext, callback)
            val added = server?.addService(service) ?: false
            if (!added) {
                // The service list only becomes real in onServiceAdded; a server that refuses the
                // service still answers connects, which looks to the phone like a watch without a
                // bridge. Rebuild it instead of keeping a server nobody can use.
                Log.w(TAG, "The GATT server refused the bridge service, restarting the bridge")
                runCatching { server?.close() }
                detailRestart()
                return
            }
            serviceAdded = false
            openedAtMs = SystemClock.elapsedRealtime()
            gattServer = server
        }.onFailure { Log.w(TAG, "Cannot open the GATT server", it) }

        registerStateReceiver()
        if (gattServer == null) {
            // Advertising without a server only invites connects that cannot be served; the
            // watchdog (already ticking) rebuilds the server within a minute.
            Log.w(TAG, "The GATT server is not up yet, the watchdog will retry")
            return
        }
        advertiser = adapter.bluetoothLeAdvertiser
        startAdvertising()
        Log.i(TAG, "Bridge started, ${outbox.pendingCount()} message(s) waiting")
    }

    /** Queue a message and try to deliver it right away. */
    fun send(message: BridgeMessage, synchronous: Boolean = false) {
        outbox.add(message, keep = message is BridgeMessage.Session, synchronous = synchronous)
        flush()
    }

    /**
     * How many finished nights still wait for the phone: the watch UI shows this as "not sent".
     *
     * Only stored sessions count. State/schedule snapshots are re-sent from the current state on every
     * reconnect and keeping them in this number made the screen report "4 sessions queued" with no
     * session in the outbox at all.
     */
    fun pending(): Int = outbox.storedCount()

    /**
     * Runs one [flushOnMain] pass and waits for it on a non-main caller. The fire-and-forget
     * [flush] only posts to the main handler, so a caller that read [pending] right after it saw
     * the old count and could stop the service before the flush ran.
     */
    fun flushAndWait(timeoutMs: Long = 2_000L) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            flushOnMain()
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        watchdogHandler.post {
            try {
                flushOnMain()
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    /** Push whatever is in the outbox to the connected phone, paced as described at [pumpFrames]. */
    fun flush() {
        watchdogHandler.post { flushOnMain() }
    }

    private fun flushOnMain() {
        synchronized(frameLock) {
            // Notifications sent before the phone wrote the notify descriptor are dropped without an
            // error while the entry is already marked as sent: a session flushed at the connect event
            // sat in the queue for days until something cleared that mark. Wait for the subscription.
            if (!subscribed) return
            val wait = subscribeReadyAtMs - SystemClock.elapsedRealtime()
            if (wait > 0) {
                // The phone answers the CCCD write, but its client enables notifications a few
                // milliseconds later; the first frame notified in that gap is dropped silently.
                watchdogHandler.postDelayed({ flushOnMain() }, wait)
                return
            }
            val server = gattServer ?: return

            // A 514-byte notification (the ATT maximum at MTU 517) never reaches this phone: frame 0
            // of the session vanished while frame 1 arrived, retry after retry. 500 bytes is kept by
            // the controller and still keeps the usual small night to a couple of frames.
            val chunkSize = minOf(mtu - 3 - BleFrames.HEADER_SIZE, MAX_CHUNK_BYTES)
                .coerceAtLeast(BleFrames.MIN_CHUNK)
            var added = false
            for (entry in outbox.all().filterNot { it.id in sent }) {
                sent += entry.id
                val encoded = BleFrames.encode(entry.id, entry.payload, chunkSize)
                Log.i(TAG, "Queued ${kindOf(entry.payload)} #${entry.id}: ${entry.payload.size} bytes, ${encoded.size} frame(s)")
                frameQueue.addAll(encoded)
                added = true
            }
            if (!added) return
            Log.i(TAG, "Bridge flushed ${outbox.pendingCount()} message(s)")
            pumpFrames()
        }
    }

    /** Sends the next queued frame, then waits [FRAME_GAP_MS] before the one after it. */
    private fun pumpFrames() {
        synchronized(frameLock) {
            if (frameInFlight) return
            val device = central
            val server = gattServer
            val characteristic = server?.getService(UUID.fromString(BleIds.SERVICE))
                ?.getCharacteristic(UUID.fromString(BleIds.TO_PHONE))
            if (device == null || server == null || characteristic == null) {
                frameQueue.clear()
                return
            }
            val frame = frameQueue.removeFirstOrNull() ?: return
            frameInFlight = true
            frameToken += 1
            val token = frameToken
            characteristic.value = frame
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val accepted = runCatching { server.notifyCharacteristicChanged(device, characteristic, false) }
                .getOrDefault(false)
            if (!accepted) {
                abortFrames("Notify failed")
                return
            }
            watchdogHandler.postDelayed(
                {
                    synchronized(frameLock) {
                        if (frameInFlight && token == frameToken) {
                            frameInFlight = false
                            pumpFrames()
                        }
                    }
                },
                FRAME_GAP_MS,
            )
        }
    }

    /**
     * Gives up on a failed transmission without losing anything: the outbox still holds every
     * unacknowledged message, so clearing `sent` makes the next flush start from the top.
     */
    private fun abortFrames(reason: String) {
        synchronized(frameLock) {
            Log.w(TAG, "$reason, ${outbox.pendingCount()} message(s) still queued; retrying the flush")
            resetFrames()
            sent.clear()
            if (subscribed) {
                watchdogHandler.postDelayed({ flushOnMain() }, ABORT_RETRY_MS)
            }
        }
    }

    private fun resetFrames() {
        synchronized(frameLock) {
            frameQueue.clear()
            frameInFlight = false
            frameToken += 1
        }
    }

    private fun clearSent() {
        synchronized(frameLock) { sent.clear() }
    }

    private fun kindOf(payload: ByteArray): String =
        BridgeMessage.decode(payload)?.let { it::class.simpleName } ?: "unknown"

    fun stop() {
        watchdogHandler.removeCallbacks(watchdog)
        advertising = false
        advertiseCalledAtMs = 0L
        serviceAdded = false
        subscribed = false
        failedLinkups = 0
        resetFrames()
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        runCatching { gattServer?.close() }
        gattServer = null
        advertiser = null
        central = null
        clearSent()
        reassembler.reset()
        resetFrames()
    }

    /** Tears the server down and builds it again after a short pause. */
    private fun detailRestart() = restart("the server needs rebuilding")

    /**
     * Restarts the whole peripheral, not just the advertiser.
     *
     * A GATT server that stopped answering cannot be repaired in place: after a Bluetooth hiccup the
     * phone connects, finds no service and drops the link, forever, while the watch keeps advertising.
     * Observed on a real watch: `The watch does not expose the bridge service` every ten seconds until
     * Bluetooth itself was cycled.
     */
    private fun restart(reason: String, delayMs: Long = RESTART_DELAY_MS) {
        if (restartScheduled) return
        restartScheduled = true
        Log.w(TAG, "Restarting the bridge: $reason")
        stop()
        watchdogHandler.postDelayed(
            {
                restartScheduled = false
                start()
            },
            delayMs,
        )
    }

    private fun registerStateReceiver() {
        if (stateReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                adapterStateReceiver,
                IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            stateReceiverRegistered = true
        }.onFailure { Log.w(TAG, "Cannot watch the Bluetooth state", it) }
    }

    /**
     * A central can drop before the connection is complete — the phone aborts a GATT connect (status 133
     * or 147) and this side never gets a callback, so the advertiser stays off and the bridge is dead
     * until the app restarts. Every [WATCHDOG_MS] the real connection list is checked, and a link that
     * exists only in memory is forgotten.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            runCatching { tick() }.onFailure { Log.w(TAG, "Bridge watchdog failed", it) }
            keepWatchdogTicking()
        }
    }

    /**
     * The only place that schedules the watchdog; calling it twice is harmless.
     *
     * Every path that ends without a working bridge has to leave this loop running, otherwise the
     * peripheral sits silent with nobody left to bring it back.
     */
    private fun keepWatchdogTicking() {
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.postDelayed(watchdog, WATCHDOG_MS)
    }

    @SuppressLint("MissingPermission")
    private fun tick() {
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        if (gattServer == null) {
            // A start that returned early (Bluetooth off, a permission, a failed open) no longer
            // silences the bridge for good: the loop outlives it and reopens the server here.
            if (manager?.adapter?.isEnabled != true) return
            Log.w(TAG, "The bridge server is down, rebuilding")
            start()
            return
        }
        val connected = manager?.getConnectedDevices(BluetoothProfile.GATT_SERVER).orEmpty()
        val live = connected.any { it.address == central?.address }
        // A server that never finished registering its service cannot serve anyone: rebuild
        // it rather than keep answering connects with an empty table.
        if (!serviceAdded && SystemClock.elapsedRealtime() - openedAtMs > SERVICE_ADD_TIMEOUT_MS) {
            restart("the bridge service never registered")
            return
        }
        // A peripheral that nobody can subscribe to is dead even if it advertises happily:
        // Android never reports a connect that is dropped at the controller level, so the
        // passage of time without a subscription is the only signal available. The window
        // doubles after every empty rebuild, so a phone that is simply out of range costs one
        // rebuild every thirty minutes, not one every two.
        val idleFor = SystemClock.elapsedRealtime() - maxOf(openedAtMs, lastLinkupMs)
        if (central == null && !subscribed && idleFor > livenessMs) {
            livenessMs = (livenessMs * 2).coerceAtMost(MAX_LIVENESS_MS)
            restart("no phone subscribed for ${idleFor / 1000}s")
            return
        }
        if (central == null && connected.isNotEmpty()) {
            // The phone is connected but the connect callback never arrived (a GATT connect
            // aborted with 133/147 leaves this side without a callback while the phone stays
            // subscribed). Without this the status line and a finished night sit in the queue
            // behind a link that is only missing from memory.
            central = connected.first()
            clearSent()
            reassembler.reset()
            Log.i(TAG, "Adopted the connected phone without a connect callback")
            onPeerConnected?.invoke()
            flush()
        } else if (central != null && !live) {
            Log.w(TAG, "The phone is gone without a disconnect callback, advertising again")
            central = null
            clearSent()
            reassembler.reset()
        }
        if (subscribed && central != null) {
            // Anything still unacknowledged is retried on every tick: a burst the phone never
            // reassembled must not wait for a link drop to be sent again.
            clearSent()
            flush()
        }
        // Nothing is connected: make sure the radio is actually advertising. Android has no
        // "am I advertising" query, and a stack hiccup can leave the callback believing it is up
        // while nothing goes on air (the watch then sat silent from 09:20 to 09:31 on 19 Dec), so
        // the advertisement is re-issued every [ADVERTISE_REFRESH_MS] until a phone shows up.
        if (central == null && advertising &&
            SystemClock.elapsedRealtime() - advertiseCalledAtMs > ADVERTISE_REFRESH_MS
        ) {
            Log.i(TAG, "Refreshing the advertising: no phone for ${(SystemClock.elapsedRealtime() - advertiseCalledAtMs) / 1000}s")
            runCatching { advertiser?.stopAdvertising(advertiseCallback) }
            advertising = false
        }
        startAdvertising()
    }

    private val watchdogHandler = Handler(Looper.getMainLooper())

    /** Starts advertising unless the phone is already connected; safe to call more than once. */
    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        if (central != null || advertising) return
        advertiseCalledAtMs = SystemClock.elapsedRealtime()
        runCatching {
            advertiser?.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                    .setConnectable(true)
                    .setTimeout(0)
                    .build(),
                AdvertiseData.Builder()
                    .addServiceUuid(ParcelUuid(UUID.fromString(BleIds.SERVICE)))
                    .setIncludeDeviceName(false)
                    .build(),
                advertiseCallback,
            )
        }.onFailure { Log.w(TAG, "Cannot advertise", it) }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            Log.i(TAG, "Advertising as bridge peripheral")
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                // The stack sometimes keeps advertising after a failed restart and then complains.
                // Treating it as success is what keeps the peripheral discoverable.
                advertising = true
                Log.w(TAG, "Advertising was already running, keeping it")
                return
            }
            advertising = false
            Log.w(TAG, "Advertising failed: $errorCode")
        }
    }

    private val callback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                central = device
                subscribed = false
                reassembler.reset()
                clearSent()
                resetFrames()
                // Advertising costs power for nothing while the link is up, and the default 30-50 ms
                // connection interval is far more than a handful of frames every 15 minutes needs.
                advertising = false
                runCatching { advertiser?.stopAdvertising(advertiseCallback) }
                // Connection parameters belong to the central: BluetoothGattServer has no
                // requestConnectionPriority, the phone asks for the low-power interval on connect.
                Log.i(TAG, "Phone connected, flushing the outbox")
                flush()
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (central?.address == device.address) central = null
                val wasSubscribed = subscribed
                subscribed = false
                clearSent()
                reassembler.reset()
                resetFrames()
                subscribeReadyAtMs = 0L
                if (!wasSubscribed) {
                    // The phone found the device and left without finding the service. Repeated a few
                    // times in a row it is not a flaky link, it is a broken peripheral.
                    failedLinkups += 1
                    if (failedLinkups >= MAX_FAILED_LINKUPS) {
                        restart("$failedLinkups connects in a row without a subscription")
                        return
                    }
                }
                startAdvertising()
                Log.i(TAG, "Phone disconnected, advertising again")
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            val registered = status == BluetoothGatt.GATT_SUCCESS
            serviceAdded = registered
            if (!registered) {
                Log.w(TAG, "The bridge service was rejected ($status), restarting the bridge")
                restart("service registration failed with $status")
                return
            }
            Log.i(TAG, "Bridge service registered")
        }

        override fun onMtuChanged(device: BluetoothDevice, newMtu: Int) {
            mtu = newMtu
            Log.i(TAG, "MTU is now $newMtu")
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            val enabled = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val disabled = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            if (responseNeeded) {
                runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
            }
            if (disabled) {
                subscribed = false
                subscribeReadyAtMs = 0L
                clearSent()
                resetFrames()
                return
            }
            if (enabled) {
                subscribed = true
                failedLinkups = 0
                lastLinkupMs = SystemClock.elapsedRealtime()
                livenessMs = MIN_LIVENESS_MS
                subscribeReadyAtMs = SystemClock.elapsedRealtime() + SUBSCRIBE_SETTLE_MS
                Log.i(TAG, "Phone subscribed, flushing the outbox")
                flush()
                onPeerConnected?.invoke()
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            if (responseNeeded) {
                runCatching { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
                    .onFailure { Log.w(TAG, "Cannot answer the characteristic write", it) }
            }
            if (characteristic.uuid != UUID.fromString(BleIds.TO_WATCH)) return
            // The old signature is deprecated but still works on the API levels this watch runs.
            val received = reassembler.feed(value) ?: return
            val message = BridgeMessage.decode(received.body) ?: run {
                Log.w(TAG, "Dropping an undecodable message")
                return
            }
            if (message is BridgeMessage.Ack) {
                val acknowledged = outbox.all().firstOrNull { it.id == message.messageId }
                outbox.remove(message.messageId)
                // An acknowledged session is stored on the phone; the outbox is the queue, so the
                // pending counter and the "synced" mark follow its size directly.
                acknowledged?.let { entry ->
                    val bridged = BridgeMessage.decode(entry.payload)
                    if (bridged is BridgeMessage.Session) {
                        val session = BridgeJson.decodeSession(bridged.payload)
                        if (session != null) {
                            TrackingState.lastSyncMs.value = System.currentTimeMillis()
                            Log.i(TAG, "Night ${session.sessionId} reached the phone")
                        }
                    }
                }
                TrackingState.pendingSessions.value = outbox.storedCount()
                Log.i(TAG, "Phone acknowledged ${message.messageId}, ${outbox.pendingCount()} left")
                return
            }
            // Acknowledge storage so the phone may drop its copy, but only once the message is handled:
            // an exception here must leave it queued on the phone rather than swallow it.
            val handled = runCatching { listener?.invoke(message) }
            if (handled.isFailure) {
                Log.w(TAG, "Cannot handle a message from the phone, leaving it queued", handled.exceptionOrNull())
                return
            }
            send(BridgeMessage.Ack(received.messageId))
        }
    }

    private fun permitted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val TAG = "BleBridge"
        const val WATCHDOG_MS = 60_000L

        /** Largest body chunk: frame with header stays at 500 bytes, below the dropped 514. */
        private const val MAX_CHUNK_BYTES = 500 - BleFrames.HEADER_SIZE

        /** One frame per this many milliseconds; see [pumpFrames]. */
        private const val FRAME_GAP_MS = 150L

        /** Pause after a failed frame before rebuilding the queue from the outbox. */
        private const val ABORT_RETRY_MS = 2_000L

        /** Let the phone finish enabling notifications after answering its CCCD write. */
        private const val SUBSCRIBE_SETTLE_MS = 300L

        /** Pause before rebuilding the peripheral, so the stack can finish tearing the old one down. */
        private const val RESTART_DELAY_MS = 3_000L

        /** How long a service may stay unregistered before the server is declared useless. */
        private const val SERVICE_ADD_TIMEOUT_MS = 20_000L

        /** Connects without a subscription in a row that mean this side, not the link, is broken. */
        private const val MAX_FAILED_LINKUPS = 3

        /** Pause after Bluetooth comes back, before a GATT server is worth opening. */
        private const val STACK_SETTLE_MS = 8_000L

        /** First window without a subscription that means the peripheral is useless. */
        private const val MIN_LIVENESS_MS = 120_000L

        /** Ceiling for that window, so a watch far from its phone is not rebuilt for ever. */
        private const val MAX_LIVENESS_MS = 30 * 60_000L

        /** With no phone around, advertising is re-issued this often in case the stack lost it. */
        private const val ADVERTISE_REFRESH_MS = 5 * 60_000L
        const val PREFS = "bridge_outbox"
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @Volatile
        private var instance: BleBridgeServer? = null

        fun get(context: Context): BleBridgeServer =
            instance ?: synchronized(this) {
                instance ?: BleBridgeServer(context).also { instance = it }
            }
    }
}

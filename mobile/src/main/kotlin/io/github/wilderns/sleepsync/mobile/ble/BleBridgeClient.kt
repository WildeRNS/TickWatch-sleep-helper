package io.github.wilderns.sleepsync.mobile.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.wilderns.sleepsync.shared.ble.BleFrames
import io.github.wilderns.sleepsync.shared.ble.BleIds
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.shared.ble.BridgeOutbox
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The phone half of the BLE bridge: scans for the watch, connects, and exchanges frames.
 *
 * The phone is the central on purpose — it has the battery to scan and the internet to reach Home
 * Assistant, while the watch only has to be connectable. Reconnects are retried with a growing delay;
 * messages the caller hands over while the link is down wait in [BridgeOutbox] and leave it only when
 * the watch acknowledges them.
 */
@SuppressLint("MissingPermission")
class BleBridgeClient private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val outbox = BridgeOutbox(prefs)
    private val handler = Handler(Looper.getMainLooper())
    private val writeLock = Any()

    @Volatile
    private var listener: ((BridgeMessage) -> Unit)? = null

    @Volatile
    private var gatt: BluetoothGatt? = null

    @Volatile
    private var scanner: BluetoothLeScanner? = null

    @Volatile
    private var scanning = false

    @Volatile
    private var subscribed = false

    /** True while the watch's characteristics are subscribed to; the UI shows it. */
    val linked = MutableStateFlow(false)

    @Volatile
    private var mtu = 23

    @Volatile
    private var transmit: BluetoothGattCharacteristic? = null

    private var writeQueue = ArrayDeque<ByteArray>()
    private val sent = HashSet<Int>()
    private var writing = false
    /** Consecutive writes the stack refused without a single callback: a dead GATT binder looks like this. */
    private var writeRefusals = 0

    /** Consecutive write callbacks that came back with an error status: the remote is gone. */
    private var failedWrites = 0
    private var attempt = 0

    /** Connects that ended without the bridge service; the watch is rebuilding itself meanwhile. */
    private var missedServices = 0

    private val reassembler = BleFrames.Reassembler()

    /**
     * Turning Bluetooth off does not reliably deliver a GATT disconnect callback — the client just
     * stops existing — so a link that is only retired in [gattCallback] stays non-null forever and
     * [start] never retries. The adapter broadcast is the one signal that always arrives.
     */
    private val adapterReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_OFF -> {
                    Log.i(TAG, "Bluetooth went off, dropping the link")
                    runCatching { scanner?.stopScan(scanCallback) }
                    scanning = false
                    val connection = gatt
                    gatt = null
                    subscribed = false
                    linked.value = false
                    transmit = null
                    reassembler.reset()
                    synchronized(writeLock) {
                        sent.clear()
                        writing = false
                        writeRefusals = 0
                        writeQueue.clear()
                    }
                    handler.removeCallbacksAndMessages(null)
                    runCatching { connection?.close() }
                }
                BluetoothAdapter.STATE_ON -> {
                    Log.i(TAG, "Bluetooth came back, reconnecting")
                    attempt = 0
                    missedServices = 0
                    start()
                }
            }
        }
    }

    init {
        runCatching { appContext.registerReceiver(adapterReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)) }
            .onFailure { Log.w(TAG, "Cannot watch the Bluetooth adapter state", it) }
    }

    fun setListener(listener: ((BridgeMessage) -> Unit)?) {
        this.listener = listener
    }

    /** Called whenever the watch subscribes again, so settings and the current state can be re-sent. */
    @Volatile
    var onPeerConnected: (() -> Unit)? = null

    /** Begin scanning and connecting; safe to call more than once. */
    fun start() {
        if (scanning || gatt != null) return
        if (!permitted(Manifest.permission.BLUETOOTH_SCAN) || !permitted(Manifest.permission.BLUETOOTH_CONNECT)) {
            Log.w(TAG, "Bluetooth permissions missing, the bridge stays down")
            return
        }
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth is off, retrying later")
            retryLater()
            return
        }
        val le = adapter.bluetoothLeScanner
        if (le == null) {
            retryLater()
            return
        }
        scanner = le
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(BleIds.SERVICE)))
            .build()
        val settings = ScanSettings.Builder()
            // The scan stops as soon as a connection is established, so a low-latency duty cycle is
            // affordable here and makes the first connection happen in seconds, not minutes.
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        runCatching { le.startScan(listOf(filter), settings, scanCallback) }
            .onSuccess {
                scanning = true
                Log.i(TAG, "Scanning for the watch bridge")
                // A scan that goes silent never returns and never fails: on 19 Dec the one started
                // at 07:04 stayed "scanning" all morning, so every later retry returned early and
                // the phone sat in DND until the screen came on at 08:47. A bounded window keeps
                // the retry loop (and its 15-minute alarm) actually trying.
                handler.postDelayed({ endScanWindow() }, SCAN_WINDOW_MS)
            }
            .onFailure { Log.w(TAG, "Cannot start scanning", it); retryLater() }
    }

    /**
     * One fresh attempt from the keep-alive alarm, which runs in Doze's temporary allowlist.
     *
     * With the screen off a scan that is already running returns nothing and never fails: the one
     * started at 07:04 on 19 Dec stayed "scanning" while the watch advertised unheard until the
     * screen came on at 08:47, and the alarm wake-ups in between all returned early on it. Every
     * wake-up therefore replaces the scan instead of trusting the old one.
     */
    fun reconnect() {
        if (gatt != null) return
        if (scanning) {
            runCatching { scanner?.stopScan(scanCallback) }
            scanning = false
        }
        handler.removeCallbacksAndMessages(null)
        attempt = 0
        start()
    }

    private fun endScanWindow() {
        if (!scanning || gatt != null) return
        runCatching { scanner?.stopScan(scanCallback) }
        scanning = false
        Log.i(TAG, "The scan window ended without the watch, retrying")
        retryLater()
    }

    fun stop() {
        runCatching { scanner?.stopScan(scanCallback) }
        scanning = false
        val connection = gatt
        gatt = null
        subscribed = false
        linked.value = false
        transmit = null
        reassembler.reset()
        synchronized(writeLock) {
            sent.clear()
            writing = false
            writeRefusals = 0
            failedWrites = 0
            writeQueue.clear()
        }
        handler.removeCallbacksAndMessages(null)
        runCatching { connection?.disconnect() }
        runCatching { connection?.close() }
    }

    /** Queue a message for the watch and try to send it now. */
    fun send(message: BridgeMessage) {
        outbox.add(message, keep = message is BridgeMessage.Session)
        flush()
    }

    fun flush() {
        val connection = gatt ?: return
        val characteristic = transmit ?: return
        if (!subscribed) return
        // Only what has not gone out on this connection: re-encoding the whole outbox on every event
        // made the two sides acknowledge the same message in a loop. `sent` is also touched by BLE
        // callbacks, so select and mark under the same lock as the write queue.
        val pending = synchronized(writeLock) {
            outbox.all().filterNot { it.id in sent }.also { selected ->
                selected.forEach { sent += it.id }
            }
        }
        if (pending.isEmpty()) return
        val chunk = (mtu - 3 - BleFrames.HEADER_SIZE).coerceAtLeast(BleFrames.MIN_CHUNK)
        val frames = pending.flatMap { entry -> BleFrames.encode(entry.id, entry.payload, chunk) }
        synchronized(writeLock) {
            writeQueue.addAll(frames)
        }
        pumpWrites(connection, characteristic)
    }

    @SuppressLint("MissingPermission")
    private fun pumpWrites(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        synchronized(writeLock) {
            if (writing) return
            val next = writeQueue.firstOrNull() ?: return
            writing = true
            characteristic.value = next
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            val accepted = runCatching { connection.writeCharacteristic(characteristic) }.getOrDefault(false)
            if (accepted) return
            writing = false
            writeRefusals += 1
            if (writeRefusals >= MAX_WRITE_REFUSALS) {
                // When the Bluetooth process restarts under us the GATT binder dies: writeCharacteristic
                // only logs DeadObjectException and returns false, no disconnect callback ever arrives,
                // and the retry loop spins forever while the watch hears nothing. Retire the link and
                // let the scanner find the watch again.
                Log.w(TAG, "The link stopped accepting writes ($writeRefusals in a row), dropping it")
                dropLink(connection)
                return
            }
            Log.w(TAG, "writeCharacteristic refused, retrying in ${WRITE_RETRY_MS}ms")
            handler.postDelayed({ pumpWrites(connection, characteristic) }, WRITE_RETRY_MS)
        }
    }

    /** Tears a dead link down so the scanner can rediscover the watch. */
    private fun dropLink(connection: BluetoothGatt) {
        synchronized(writeLock) {
            writing = false
            writeRefusals = 0
            failedWrites = 0
            writeQueue.clear()
        }
        subscribed = false
        linked.value = false
        transmit = null
        reassembler.reset()
        synchronized(writeLock) {
            sent.clear()
            writing = false
            writeRefusals = 0
            failedWrites = 0
            writeQueue.clear()
        }
        if (gatt === connection) gatt = null
        handler.removeCallbacksAndMessages(null)
        runCatching { connection.disconnect() }
        runCatching { connection.close() }
        retryLater()
    }

    private fun retryLater() {
        attempt++
        val base = (RETRY_BASE_MS * attempt).coerceAtMost(RETRY_MAX_MS)
        // A watch that answers connects without a service is rebuilding its peripheral. Waiting a
        // minute instead of ten seconds keeps the phone from turning a slow repair into a storm.
        val delayMs = if (missedServices >= MISSES_BEFORE_SLOW) maxOf(base, RETRY_SLOW_MS) else base
        handler.postDelayed({ start() }, delayMs)
        Log.i(TAG, "Bridge retry $attempt in ${delayMs / 1000}s")
    }

    /** Drops the cached service table; without it a stale cache hides a repaired watch forever. */
    @SuppressLint("PrivateApi")
    private fun BluetoothGatt.refresh(): Boolean = runCatching {
        BluetoothGatt::class.java.getMethod("refresh").invoke(this) as Boolean
    }.getOrDefault(false)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            Log.i(TAG, "Found ${result.device.address}, rssi=${result.rssi}")
            connect(result.device)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.firstOrNull()?.let { connect(it.device) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "Scan failed: $errorCode")
            scanning = false
            retryLater()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        if (gatt != null) return
        runCatching { scanner?.stopScan(scanCallback) }
        scanning = false
        Log.i(TAG, "Connecting to ${device.address}")
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) {
            // A callback from a retired BluetoothGatt must not tear down the replacement link.
            if (gatt !== connection) {
                Log.w(TAG, "Ignoring a connection callback from a retired GATT")
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                attempt = 0
                // 100-200 ms interval instead of the default 30-50 ms: the bridge carries a handful of
                // frames every 15 minutes, so latency does not matter and the radio power does.
                val asked = connection.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                Log.i(TAG, "Connected, low-power interval requested=$asked, discovering services")
                connection.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "Disconnected (status $status)")
                subscribed = false
                missedServices = 0
                linked.value = false
                transmit = null
                reassembler.reset()
                synchronized(writeLock) { sent.clear() }
                runCatching { connection.close() }
                gatt = null
                retryLater()
            }
        }

        @SuppressLint("MissingPermission", "NewApi")
        override fun onServiceChanged(connection: BluetoothGatt) {
            // A restarted watch registers its GATT server anew with fresh handles, so the cached
            // service table points at dead characteristics and notifications go nowhere: the phone
            // went on showing the last state it heard until it was restarted. Read the table again
            // and let the usual discovery path re-subscribe.
            Log.i(TAG, "The watch changed its services, rediscovering")
            subscribed = false
            transmit = null
            linked.value = false
            // A service-table change invalidates every handle and every id sent on the old handles:
            // without clearing `sent`, the session that had been marked sent on the old table is
            // filtered out after the re-subscribe and is never retried.
            reassembler.reset()
            synchronized(writeLock) {
                sent.clear()
                writing = false
                writeRefusals = 0
                failedWrites = 0
                writeQueue.clear()
            }
            if (!connection.discoverServices()) {
                Log.w(TAG, "Cannot rediscover the watch services, dropping the link")
                dropLink(connection)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) {
            val service = connection.getService(UUID.fromString(BleIds.SERVICE))
            if (service == null) {
                missedServices += 1
                Log.w(TAG, "The watch does not expose the bridge service (miss $missedServices)")
                // A connect caches the (empty) service table on the phone side; without dropping it a
                // repaired watch stays invisible until Bluetooth is restarted.
                runCatching { connection.refresh() }
                connection.disconnect()
                return
            }
            val incoming = service.getCharacteristic(UUID.fromString(BleIds.TO_PHONE))
                ?: run {
                    missedServices += 1
                    Log.w(TAG, "The watch bridge service has no notify characteristic")
                    runCatching { connection.refresh() }
                    dropLink(connection)
                    return
                }
            val transmitCharacteristic = service.getCharacteristic(UUID.fromString(BleIds.TO_WATCH))
                ?: run {
                    missedServices += 1
                    Log.w(TAG, "The watch bridge service has no write characteristic")
                    runCatching { connection.refresh() }
                    dropLink(connection)
                    return
                }
            transmit = transmitCharacteristic
            connection.requestMtu(REQUEST_MTU)
            connection.setCharacteristicNotification(incoming, true)
            val descriptor = incoming.getDescriptor(CCCD)
            if (descriptor == null) {
                Log.w(TAG, "No notification descriptor")
                dropLink(connection)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val status = connection.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (status != BluetoothStatusCodes.SUCCESS) {
                    Log.w(TAG, "Cannot subscribe to notifications: $status")
                    dropLink(connection)
                }
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                val started = connection.writeDescriptor(descriptor)
                if (!started) {
                    Log.w(TAG, "Cannot subscribe to notifications (legacy API)")
                    dropLink(connection)
                }
            }
        }

        override fun onMtuChanged(connection: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtu = newMtu
                Log.i(TAG, "MTU is now $newMtu")
            } else {
                Log.w(TAG, "MTU request failed with status $status (keeping $mtu)")
            }
        }

        override fun onDescriptorWrite(
            connection: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (descriptor.uuid != CCCD) return
            subscribed = status == BluetoothGatt.GATT_SUCCESS
            Log.i(TAG, "Subscribed=$subscribed")
            if (subscribed) {
                linked.value = true
                missedServices = 0
                onPeerConnected?.invoke()
                flush()
            } else {
                // A failed CCCD write leaves the GATT connected but notification-dead; start() would
                // refuse to scan on a non-null gatt. Retire the link so the retry loop reconnects.
                dropLink(connection)
            }
        }

        override fun onCharacteristicWrite(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            synchronized(writeLock) {
                writing = false
                writeRefusals = 0
                // Without this the head of the queue was written forever: the callback advanced
                // nothing, so the same frame went out again and again.
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    failedWrites = 0
                    writeQueue.removeFirstOrNull()
                } else {
                    failedWrites += 1
                }
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Write failed with status $status")
                // The remote side can vanish without a disconnect callback: the watch app died at
                // 09:52 on 19 Dec and the phone wrote into the void 268 times in a minute, never
                // rescanning because its GATT still looked connected. After a few failures in a
                // row the link is treated as dead and the scanner takes over.
                if (failedWrites >= MAX_FAILED_WRITES) {
                    Log.w(TAG, "The link failed $failedWrites writes in a row, dropping it")
                    dropLink(connection)
                    return
                }
            }
            transmit?.let { pumpWrites(connection, it) }
        }

        // The deprecated overload is still the one the platform calls on every Android version.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onFrame(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            onFrame(value)
        }
    }

    private fun onFrame(frame: ByteArray) {
        val received = reassembler.feed(frame) ?: return
        val message = BridgeMessage.decode(received.body) ?: run {
            Log.w(TAG, "Dropping an undecodable message")
            return
        }
        if (message is BridgeMessage.Ack) {
            outbox.remove(message.messageId)
            Log.i(TAG, "Watch acknowledged ${message.messageId}, ${outbox.pendingCount()} left")
            return
        }
        // Ack only after the handler has stored the message: a session the phone could not save must
        // stay in the watch's queue for a retry, not vanish behind an acknowledgement.
        val handler = listener ?: run {
            Log.w(TAG, "No bridge listener for a message from the watch; leaving it queued")
            return
        }
        val handled = runCatching { handler(message) }
        if (handled.isFailure) {
            Log.w(TAG, "Cannot handle a message from the watch, leaving it queued", handled.exceptionOrNull())
            return
        }
        send(BridgeMessage.Ack(received.messageId))
    }

    private fun permitted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "BleBridge"
        private const val PREFS = "bridge_outbox"
        /** How long one scan may go without a result before the retry loop starts another. */
        private const val SCAN_WINDOW_MS = 30_000L
        private const val REQUEST_MTU = 517
        private const val RETRY_BASE_MS = 10_000L
        /** Connects without a service after which the phone backs off to a repair-friendly pace. */
        private const val MISSES_BEFORE_SLOW = 2
        private const val RETRY_SLOW_MS = 60_000L

        private const val RETRY_MAX_MS = 120_000L
        private const val WRITE_RETRY_MS = 250L
        /** Refusals in a row (~1.5 s at [WRITE_RETRY_MS]) after which the GATT link counts as dead. */
        private const val MAX_WRITE_REFUSALS = 6
        /** Write callbacks in a row that came back with an error before the link counts as dead. */
        private const val MAX_FAILED_WRITES = 5
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @Volatile
        private var instance: BleBridgeClient? = null

        fun get(context: Context): BleBridgeClient =
            instance ?: synchronized(this) {
                instance ?: BleBridgeClient(context).also { instance = it }
            }
    }
}

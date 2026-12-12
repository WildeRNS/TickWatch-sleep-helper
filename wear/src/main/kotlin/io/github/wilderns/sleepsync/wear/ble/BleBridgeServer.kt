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
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import io.github.wilderns.sleepsync.shared.ble.BleFrames
import io.github.wilderns.sleepsync.shared.ble.BridgeOutbox
import io.github.wilderns.sleepsync.shared.ble.BleIds
import io.github.wilderns.sleepsync.shared.ble.BridgeJson
import io.github.wilderns.sleepsync.shared.ble.BridgeMessage
import io.github.wilderns.sleepsync.wear.TrackingState
import io.github.wilderns.sleepsync.wear.sync.PendingQueue
import java.util.UUID

/**
 * The watch half of the BLE bridge: a GATT peripheral the phone connects to.
 *
 * The watch never talks to the network itself — Wi-Fi is a toggle that cannot be assumed on, and an
 * app cannot switch it on anyway. Outbound messages are written to a persistent outbox first and only
 * removed once the phone acknowledges them, so a night survives a dead battery, a reboot or a walk out
 * of range.
 */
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

    fun setListener(listener: ((BridgeMessage) -> Unit)?) {
        this.listener = listener
    }

    /** Opens the GATT server and starts advertising; safe to call more than once. */
    fun start() {
        if (gattServer != null) return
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
            server?.addService(service)
            gattServer = server
        }.onFailure { Log.w(TAG, "Cannot open the GATT server", it) }

        advertiser = adapter.bluetoothLeAdvertiser
        startAdvertising()
        watchdogHandler.postDelayed(watchdog, WATCHDOG_MS)
        Log.i(TAG, "Bridge started, ${outbox.pendingCount()} message(s) waiting")
    }

    /** Queue a message and try to deliver it right away. */
    fun send(message: BridgeMessage) {
        outbox.add(message, keep = message is BridgeMessage.Session)
        flush()
    }

    /** Push whatever is in the outbox to the connected phone. */
    fun flush() {
        val device = central ?: return
        val server = gattServer ?: return
        val characteristic = server.getService(UUID.fromString(BleIds.SERVICE))
            ?.getCharacteristic(UUID.fromString(BleIds.TO_PHONE)) ?: return

        val chunkSize = (mtu - 3 - BleFrames.HEADER_SIZE).coerceAtLeast(BleFrames.MIN_CHUNK)
        for (entry in outbox.all().filterNot { it.id in sent }) {
            sent += entry.id
            val frames = BleFrames.encode(entry.id, entry.payload, chunkSize)
            for (frame in frames) {
                characteristic.value = frame
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                val sent = runCatching { server.notifyCharacteristicChanged(device, characteristic, false) }
                    .getOrDefault(false)
                if (!sent) {
                    Log.w(TAG, "Notify failed, ${outbox.pendingCount()} message(s) still queued")
                    return
                }
            }
        }
        Log.i(TAG, "Bridge flushed ${outbox.pendingCount()} message(s)")
    }

    fun stop() {
        watchdogHandler.removeCallbacks(watchdog)
        advertising = false
        runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        runCatching { gattServer?.close() }
        gattServer = null
        advertiser = null
        central = null
    }

    /**
     * A central can drop before the connection is complete — the phone aborts a GATT connect (status 133
     * or 147) and this side never gets a callback, so the advertiser stays off and the bridge is dead
     * until the app restarts. Every [WATCHDOG_MS] the real connection list is checked, and a link that
     * exists only in memory is forgotten.
     */
    private val watchdog = object : Runnable {
        @SuppressLint("MissingPermission")
        override fun run() {
            runCatching {
                val manager = appContext.getSystemService(BluetoothManager::class.java)
                val connected = manager?.getConnectedDevices(BluetoothProfile.GATT_SERVER).orEmpty()
                val live = connected.any { it.address == central?.address }
                if (central == null && connected.isNotEmpty()) {
                    // The phone is connected but the connect callback never arrived (a GATT connect
                    // aborted with 133/147 leaves this side without a callback while the phone stays
                    // subscribed). Without this the status line and a finished night sit in the queue
                    // behind a link that is only missing from memory.
                    central = connected.first()
                    sent.clear()
                    reassembler.reset()
                    Log.i(TAG, "Adopted the connected phone without a connect callback")
                    onPeerConnected?.invoke()
                    flush()
                } else if (central != null && !live) {
                    Log.w(TAG, "The phone is gone without a disconnect callback, advertising again")
                    central = null
                    sent.clear()
                    reassembler.reset()
                }
                startAdvertising()
            }.onFailure { Log.w(TAG, "Bridge watchdog failed", it) }
            watchdogHandler.postDelayed(this, WATCHDOG_MS)
        }
    }

    private val watchdogHandler = Handler(Looper.getMainLooper())

    /** Starts advertising unless the phone is already connected; safe to call more than once. */
    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        if (central != null || advertising) return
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
            advertising = false
            Log.w(TAG, "Advertising failed: $errorCode")
        }
    }

    private val callback = object : BluetoothGattServerCallback() {

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                central = device
                reassembler.reset()
                sent.clear()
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
                sent.clear()
                reassembler.reset()
                startAdvertising()
                Log.i(TAG, "Phone disconnected, advertising again")
            }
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
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (enabled) {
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
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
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
                // An acknowledged session is stored on the phone, so it must also leave the Data
                // Layer queue: otherwise the watch keeps reporting a night as "not sent" forever.
                acknowledged?.let { entry ->
                    val bridged = BridgeMessage.decode(entry.payload)
                    if (bridged is BridgeMessage.Session) {
                        val session = BridgeJson.decodeSession(bridged.payload)
                        if (session != null) {
                            val queue = PendingQueue(appContext)
                            queue.replace(queue.all().filterNot { it.sessionId == session.sessionId })
                            TrackingState.pendingSessions.value = queue.size()
                            TrackingState.lastSyncMs.value = System.currentTimeMillis()
                            Log.i(TAG, "Night ${session.sessionId} reached the phone")
                        }
                    }
                }
                Log.i(TAG, "Phone acknowledged ${message.messageId}, ${outbox.pendingCount()} left")
                return
            }
            // Acknowledge storage so the phone may drop its copy.
            send(BridgeMessage.Ack(received.messageId))
            listener?.invoke(message)
        }
    }

    private fun permitted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val TAG = "BleBridge"
        const val WATCHDOG_MS = 60_000L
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

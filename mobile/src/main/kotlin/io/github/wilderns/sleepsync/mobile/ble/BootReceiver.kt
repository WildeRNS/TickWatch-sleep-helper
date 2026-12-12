package io.github.wilderns.sleepsync.mobile.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings the bridge back after a reboot. A boot broadcast is one of the few moments Android lets an
 * app start a foreground service from the background, and it is also when the BLE link is certainly
 * gone, so both the keep-alive chain and the service are restarted here.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        Log.i(TAG, "Boot completed: restarting the bridge")
        BridgeKeepAlive.schedule(context)
        BleBridgeService.start(context)
    }

    private companion object {
        const val TAG = "BridgeKeepAlive"
    }
}

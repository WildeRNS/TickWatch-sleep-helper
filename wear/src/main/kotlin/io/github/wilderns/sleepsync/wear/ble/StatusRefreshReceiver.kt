package io.github.wilderns.sleepsync.wear.ble

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.wilderns.sleepsync.wear.BridgeApp

/**
 * Runs on the `setAndAllowWhileIdle` wake-up while the watch dozes.
 *
 * It re-arms the alarm first, so a failed publish cannot stop the chain, and then asks the app to send
 * a state. If the phone is not connected at that instant the message waits in the outbox and leaves on
 * the next connection, which keeps the status line honest without binding battery life to the timer.
 */
class StatusRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        StatusRefresh.schedule(context)
        (context.applicationContext as? BridgeApp)?.publishStatusNow()
    }
}

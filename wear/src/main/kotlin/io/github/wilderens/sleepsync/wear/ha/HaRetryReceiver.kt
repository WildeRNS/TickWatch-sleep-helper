package io.github.wilderens.sleepsync.wear.ha

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Fires when a state could not be published and the alarm goes off again.
 *
 * The publisher re-arms the alarm while the state is still pending, so a night that ended with the
 * Wi-Fi toggle off is delivered as soon as the radio comes back, even if no service is running.
 */
class HaRetryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HomeAssistantPublisher.ACTION_RETRY) return
        Log.i(TAG, "Retry alarm fired")
        HomeAssistantPublisher.get(context).flush()
    }

    private companion object {
        const val TAG = "HomeAssistant"
    }
}

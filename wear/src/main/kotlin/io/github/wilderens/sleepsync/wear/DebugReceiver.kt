package io.github.wilderens.sleepsync.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.wilderens.sleepsync.wear.ha.HomeAssistantPublisher

/**
 * Debug-only triggers, so a publish or a state transition can be tested without fighting a watch
 * that goes back to sleep before a tap can land. Compiled out of release builds by [BuildConfig].
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        when (intent.action) {
            ACTION_PUBLISH -> {
                val asleep = intent.getBooleanExtra(EXTRA_ASLEEP, false)
                HomeAssistantPublisher.get(context).publish(asleep, null, 0, force = true)
                Log.i(TAG, "Debug publish requested: asleep=$asleep")
            }
        }
    }

    companion object {
        private const val TAG = "DebugReceiver"
        const val ACTION_PUBLISH = "io.github.wilderens.sleepsync.wear.DEBUG_PUBLISH"
        const val EXTRA_ASLEEP = "asleep"
    }
}

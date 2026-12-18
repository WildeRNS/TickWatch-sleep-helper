package io.github.wilderns.sleepsync.mobile.dnd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Window-edge alarms of the phone-only "DND while the watch is charging" schedule. */
class ChargerDndReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Charger DND alarm fired: $action")
        ChargerDnd.sync(context, "alarm")
        ChargerDnd.rearm(context)
    }

    private companion object {
        const val TAG = "ChargerDnd"
    }
}

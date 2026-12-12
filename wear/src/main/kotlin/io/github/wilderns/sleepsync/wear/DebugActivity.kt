package io.github.wilderns.sleepsync.wear

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import io.github.wilderns.sleepsync.wear.ha.HomeAssistantPublisher
import io.github.wilderns.sleepsync.wear.sleep.SleepTrackingService

/**
 * Debug-only test trigger:
 * `am start -n io.github.wilderns.sleepsync/.wear.DebugActivity --ez asleep true --el minutes 42 --el since <epochMs>`.
 *
 * `minutes` and `since` are optional and exist so the helper writes (`input_datetime`, `input_number`)
 * can be exercised without waiting for a real night.
 *
 * A broadcast receiver was tried first and Android refused to deliver it ("Background execution not
 * allowed") whenever the watch was idle, which is exactly the state the watch spends the night in.
 * An explicitly launched activity always runs. Release builds ignore it.
 */
class DebugActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) {
            finish()
            return
        }
        if (intent.getBooleanExtra("motion", false)) {
            // Exercises the wake-up rule: one trigger is a stir, two within fifteen minutes end the night.
            Log.i(TAG, "Debug motion trigger requested")
            startForegroundService(
                Intent(this, SleepTrackingService::class.java)
                    .setAction(SleepTrackingService.ACTION_DEBUG_MOTION),
            )
            finish()
            return
        }
        val asleep = intent.getBooleanExtra("asleep", false)
        val minutes = intent.getLongExtra("minutes", 0L).toInt()
        val since = intent.getLongExtra("since", 0L).takeIf { it > 0L }
        Log.i(TAG, "Debug publish requested: asleep=$asleep minutes=$minutes since=$since")
        HomeAssistantPublisher.get(this).publish(asleep, if (asleep) since else null, minutes, force = true)
        finish()
    }

    private companion object {
        const val TAG = "DebugActivity"
    }
}

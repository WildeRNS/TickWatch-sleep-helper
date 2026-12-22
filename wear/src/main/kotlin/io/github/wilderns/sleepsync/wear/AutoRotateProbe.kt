package io.github.wilderns.sleepsync.wear

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TEMPORARY diagnostic (2026-12-21): records when the watch's auto-rotate setting is switched on.
 *
 * The watch kept coming back with `accelerometer_rotation=1` after being turned off, and nothing in
 * this app, the settings UI or the installed packages' code explains the writer. Keep a content
 * observer on the key so the next flip leaves a timestamp in the app's external files dir (readable
 * with `adb shell cat` without root) together with the state around it: screen, charger, battery,
 * ringer, DND and whether a sleep session was running. Remove once the source is identified.
 */
object AutoRotateProbe {

    private const val TAG = "AutoRotateProbe"
    private const val KEY = Settings.System.ACCELEROMETER_ROTATION
    private const val FILE_NAME = "autorotate.log"

    private var registered = false
    private var lastValue: Int? = null

    fun start(context: Context) {
        if (registered) return
        val app = context.applicationContext
        val resolver = app.contentResolver
        lastValue = read(resolver)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChange(selfChange, null)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val now = read(resolver)
                if (now == lastValue) return
                val old = lastValue
                lastValue = now
                record(app, "${old ?: "?"} -> ${now ?: "?"}")
            }
        }
        runCatching {
            resolver.registerContentObserver(Settings.System.getUriFor(KEY), false, observer)
            registered = true
        }.onFailure { Log.w(TAG, "Cannot watch $KEY", it) }
        record(app, "probe registered, value=${lastValue ?: "?"}")
    }

    private fun read(resolver: ContentResolver): Int? =
        runCatching { Settings.System.getInt(resolver, KEY) }.getOrNull()

    private fun record(context: Context, change: String) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val sticky = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        val level = sticky?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && s > 0) l * 100 / s else -1
        } ?: -1
        val userRotation = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.USER_ROTATION)
        }.getOrDefault(-1)
        val zen = runCatching {
            Settings.Global.getInt(context.contentResolver, "zen_mode", -1)
        }.getOrDefault(-1)
        val ringer = am?.ringerMode ?: -1
        val screenOn = pm?.isInteractive ?: false
        val tracking = TrackingState.running.value
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$stamp $change user_rotation=$userRotation screenOn=$screenOn " +
            "plugged=$plugged battery=$level ringerMode=$ringer zen=$zen tracking=$tracking"
        Log.i(TAG, line)
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            File(dir, FILE_NAME).appendText(line + "\n")
        }.onFailure { Log.w(TAG, "Cannot write $FILE_NAME", it) }
    }
}

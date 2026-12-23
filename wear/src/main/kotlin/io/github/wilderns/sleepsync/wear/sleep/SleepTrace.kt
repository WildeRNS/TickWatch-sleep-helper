package io.github.wilderns.sleepsync.wear.sleep

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent overnight trace in the app's external files directory
 * (`/sdcard/Android/data/io.github.wilderns.sleepsync/files/sleep_trace.log`).
 *
 * Logcat is a ring buffer in RAM and is recycled before morning; the private file used before this
 * could only be read with root. This file survives the night and is readable over adb, so the
 * detector's per-epoch decisions can be compared with the phone's own screen-usage history the
 * next day. It rotates at [MAX_BYTES] and keeps one previous file.
 */
object SleepTrace {

    private const val TAG = "SleepTrace"
    private const val FILE_NAME = "sleep_trace.log"
    private const val MAX_BYTES = 512 * 1024L

    @Synchronized
    fun log(context: Context, message: String) {
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val file = File(dir, FILE_NAME)
            if (file.length() > MAX_BYTES) {
                val old = File(dir, "$FILE_NAME.1")
                if (old.exists()) old.delete()
                file.renameTo(old)
            }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            file.appendText("$stamp $message\n")
        }.onFailure { Log.w(TAG, "Unable to append to $FILE_NAME", it) }
    }
}

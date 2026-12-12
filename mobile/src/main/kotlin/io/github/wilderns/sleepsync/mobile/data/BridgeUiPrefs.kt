package io.github.wilderns.sleepsync.mobile.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phone-only display options.
 *
 * The detailed notification is a preference, not a protocol message: it changes what this phone shows
 * and nothing else, so it must not be mirrored to the watch (which has no notification to configure).
 */
object BridgeUiPrefs {

    private const val PREFS = "bridge_ui"
    private const val KEY_RICH = "rich_notification"

    private val _rich = MutableStateFlow(false)

    /** True when the bridge notification shows battery, link, sleep state and the wake button. */
    val rich: StateFlow<Boolean> = _rich.asStateFlow()

    fun load(context: Context) {
        _rich.value = prefs(context).getBoolean(KEY_RICH, true)
    }

    fun store(context: Context, value: Boolean) {
        _rich.value = value
        prefs(context).edit().putBoolean(KEY_RICH, value).apply()
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

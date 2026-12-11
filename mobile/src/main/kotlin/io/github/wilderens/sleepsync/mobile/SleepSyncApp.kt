package io.github.wilderens.sleepsync.mobile

import android.app.Application
import io.github.wilderens.sleepsync.mobile.ble.BleBridgeService
import io.github.wilderens.sleepsync.mobile.ha.HomeAssistantPublisher

/**
 * Starts background pieces that must not depend on the UI being open.
 *
 * Home Assistant publishing has to follow the watch even when the phone screen stays in a pocket all
 * night, so the collector is started here instead of from a composable.
 */
class SleepSyncApp : Application() {

    override fun onCreate() {
        super.onCreate()
        HomeAssistantPublisher.get(this).start()
        // The watch reaches the world through this phone over BLE, so the bridge must not depend on
        // the UI being open. Starting a foreground service from the background can be refused, which
        // is why the activity starts it again whenever it is in the foreground.
        BleBridgeService.start(this)
    }
}

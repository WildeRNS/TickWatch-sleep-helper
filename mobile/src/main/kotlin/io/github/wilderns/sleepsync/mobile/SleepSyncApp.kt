package io.github.wilderns.sleepsync.mobile

import android.app.Application
import io.github.wilderns.sleepsync.mobile.ble.BleBridgeService
import io.github.wilderns.sleepsync.mobile.ble.BridgeKeepAlive
import io.github.wilderns.sleepsync.mobile.ha.HomeAssistantPublisher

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
        // the UI being open. Starting a foreground service from the background is refused on Android
        // 12+ (ForegroundServiceStartNotAllowedException), which is exactly what a background process
        // start looks like, so an alarm carries the job instead and the UI starts the service directly.
        BleBridgeService.start(this)
        BridgeKeepAlive.schedule(this)
    }
}

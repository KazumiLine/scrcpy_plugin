package io.mo.scrcpy_plugin

import android.app.Activity
import android.os.Bundle
import io.mo.scrcpy_plugin.service.UplinkForegroundService

/**
 * Headless entry to start the uplink process (no UI).
 * Used after install/reboot when BOOT_COMPLETED has not run yet:
 *   adb shell am start -n io.mo.scrcpy_plugin/.BootstrapActivity
 */
class BootstrapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UplinkForegroundService.start(applicationContext)
        finish()
    }
}

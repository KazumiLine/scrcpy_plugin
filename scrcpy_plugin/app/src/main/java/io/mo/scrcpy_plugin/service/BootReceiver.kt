package io.mo.scrcpy_plugin.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.mo.scrcpy_plugin.PluginLog

/** 开机自动启动上行前台服务。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return
        PluginLog.b("Boot") { "BOOT_COMPLETED -> start uplink service" }
        UplinkForegroundService.start(context.applicationContext)
    }
}

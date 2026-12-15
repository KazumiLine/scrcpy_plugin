package io.mo.scrcpy_plugin.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.R
import io.mo.scrcpy_plugin.ScrcpyPluginApplication
import io.mo.scrcpy_plugin.core.Constants

/**
 * 开机自启的前台服务：维持进程存活 + 通知。
 * 音訊/視訊上行 socket 由 [ScrcpyPluginApplication] 启动（可幂等重复调用）。
 */
class UplinkForegroundService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForegroundCompat()
        // Idempotent: Application may already have started these.
        app().uplinkController.startUplink()
        app().videoUplinkController.startUplink()
        PluginLog.b("FgService") { "uplink foreground service started (audio+video)" }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        // Keep sockets alive if process survives; only stop when service is torn down
        // intentionally. Application may restart them on next process create.
        PluginLog.b("FgService") { "uplink foreground service stopped" }
        super.onDestroy()
    }

    private fun app(): ScrcpyPluginApplication = application as ScrcpyPluginApplication

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                Constants.NOTIF_CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun startForegroundCompat() {
        val notif: Notification = NotificationCompat.Builder(this, Constants.NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_running))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                Constants.NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(Constants.NOTIF_ID, notif)
        }
    }

    companion object {
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, UplinkForegroundService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, UplinkForegroundService::class.java))
        }
    }
}

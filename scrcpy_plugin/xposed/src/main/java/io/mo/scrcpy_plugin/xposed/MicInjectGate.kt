package io.mo.scrcpy_plugin.xposed

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.SourceType
import io.mo.scrcpy_plugin.xposed.camera.CameraInjectGate

/**
 * Decides whether virtual-mic PCM should be opened for a hooked process.
 *
 * Avoids fanout/provider spam from background system apps (wallpaper, GMS, …)
 * that lack INTERNET or hit EPERM on loopback sockets.
 */
object MicInjectGate {

    private const val TAG = "ScrcpyPlugin-MicGate"

    fun shouldInject(ctx: Context, pkg: String): Boolean {
        if (XposedHookGate.shouldSkipAudioHooks(pkg)) return false
        if (pkg == Constants.APP_PACKAGE) return false
        return when (XBridge.resolveSource(ctx, pkg)) {
            SourceType.REAL_MIC, SourceType.SILENCE -> false
            SourceType.FILE, SourceType.STREAM -> {
                val fg = CameraInjectGate.isProcessForeground(ctx)
                val recording = MicSessionTracker.hasActiveSession()
                if (!fg && !recording) {
                    Log.i(TAG, "skip mic inject: not foreground and no active AudioRecord pkg=$pkg")
                    return false
                }
                true
            }
        }
    }

    fun canUseTcpFanout(ctx: Context): Boolean {
        return runCatching {
            ctx.packageManager.checkPermission(
                android.Manifest.permission.INTERNET,
                ctx.packageName
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
}

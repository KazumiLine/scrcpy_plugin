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

    /**
     * @param nativeRecentlyActive native hook（AAudio / OpenSL / AudioRecord::read）近期是否有
     *        輸入活動。WhatsApp 等全 native 錄音的 App 在背景 / 息屏 / PiP 時，靠這個維持注入。
     */
    fun shouldInject(ctx: Context, pkg: String, nativeRecentlyActive: Boolean = false): Boolean {
        val skipped = XposedHookGate.shouldSkipAudioHooks(pkg) || pkg == Constants.APP_PACKAGE
        val wantsInject = when (XBridge.resolveSource(ctx, pkg)) {
            SourceType.FILE, SourceType.STREAM -> true
            SourceType.REAL_MIC, SourceType.SILENCE -> false
        }
        if (skipped || !wantsInject) return false
        val fg = CameraInjectGate.isProcessForeground(ctx)
        val recording = MicSessionTracker.hasActiveSession()
        val ok = MicInjectPolicy.shouldInject(
            skipped = false,
            wantsInject = true,
            foreground = fg,
            javaRecording = recording,
            nativeActive = nativeRecentlyActive,
        )
        if (!ok) {
            Log.i(
                TAG,
                "skip mic inject: not foreground, no active AudioRecord, no recent native input pkg=$pkg"
            )
        }
        return ok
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

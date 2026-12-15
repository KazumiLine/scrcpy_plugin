package io.mo.scrcpy_plugin.xposed.camera

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.util.Log
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.SourceType
import io.mo.scrcpy_plugin.xposed.XBridge
import io.mo.scrcpy_plugin.xposed.XposedHookGate

/**
 * Decides whether camera injection should be active for a package.
 *
 * Prefer the foreground app only: each hooked process opens its own
 * MediaCodec + fanout TCP client. Concurrent decoders thrash emulator
 * goldfish H.264 and eventually hang the preview.
 */
object CameraInjectGate {

    private const val TAG = "ScrcpyPlugin-CamGate"

    fun shouldInject(ctx: Context, pkg: String): Boolean {
        if (XposedHookGate.shouldSkipCameraHooks(pkg)) return false
        if (pkg == Constants.APP_PACKAGE) return false
        return when (XBridge.resolveSource(ctx, pkg)) {
            SourceType.REAL_MIC, SourceType.SILENCE -> false
            SourceType.FILE, SourceType.STREAM -> {
                if (!isProcessForeground(ctx)) {
                    Log.i(TAG, "skip inject: not foreground pkg=$pkg")
                    return false
                }
                true
            }
        }
    }

    /**
     * True when this process is interactive / visible.
     * Fail-open on errors so inject still works if ActivityManager is restricted.
     */
    fun isProcessForeground(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return true
            val pid = Process.myPid()
            val info = am.runningAppProcesses?.firstOrNull { it.pid == pid } ?: return false
            // FOREGROUND=100, FOREGROUND_SERVICE=125, VISIBLE=200
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } catch (t: Throwable) {
            Log.w(TAG, "foreground check failed: ${t.message}")
            true
        }
    }

    fun reportFrame(ctx: Context, pkg: String, bytes: Int, width: Int, height: Int, codec: String) {
        if (bytes <= 0) return
        runCatching {
            val extras = Bundle().apply {
                putString("package", pkg)
                putLong("time", System.currentTimeMillis())
                putInt("delta_frames", 1)
                putLong("delta_bytes", bytes.toLong())
                putInt("width", width)
                putInt("height", height)
                putString("codec", codec)
            }
            io.mo.scrcpy_plugin.xposed.ProviderAccess.contentResolver(ctx).call(
                android.net.Uri.parse("content://${Constants.PROVIDER_RUNTIME}"),
                Constants.METHOD_VIDEO_INTERCEPT,
                pkg,
                extras
            )
        }.onFailure {
            Log.w(TAG, "report failed: ${it.message}")
        }
    }
}

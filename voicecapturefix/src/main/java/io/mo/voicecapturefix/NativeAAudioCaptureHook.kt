package io.mo.voicecapturefix

import com.bytedance.shadowhook.ShadowHook
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native AAudio hooks via shadowhook:
 * - AAudioStreamBuilder_setUsage
 * - AAudioStreamBuilder_setAllowedCapturePolicy
 * - AAudioStreamBuilder_openStream (force ALLOW_CAPTURE_BY_ALL before open)
 */
object NativeAAudioCaptureHook {

    private const val TAG = VoiceCaptureFixEntry.TAG
    private val installed = AtomicBoolean(false)

    fun install(pkg: String): Boolean {
        if (!installed.compareAndSet(false, true)) return true

        val initOk = runCatching {
            ShadowHook.init(
                ShadowHook.ConfigBuilder()
                    .setMode(ShadowHook.Mode.UNIQUE)
                    .setDebuggable(false)
                    .build()
            )
            true
        }.onFailure {
            XposedBridge.log("$TAG: ShadowHook.init failed: ${it.message}")
            XposedBridge.log(it)
        }.getOrDefault(false)

        if (!initOk) {
            installed.set(false)
            return false
        }

        val libOk = runCatching { System.loadLibrary("voicecapturefix_native") }
            .onFailure {
                XposedBridge.log("$TAG: loadLibrary failed: ${it.message}")
                XposedBridge.log(it)
            }
            .isSuccess
        if (!libOk) {
            installed.set(false)
            return false
        }

        val rc = runCatching { nativeInstall() }
            .onFailure {
                XposedBridge.log("$TAG: nativeInstall throw: ${it.message}")
                XposedBridge.log(it)
            }
            .getOrDefault(-1)
        if (rc != 0) {
            installed.set(false)
            XposedBridge.log("$TAG: nativeInstall rc=$rc")
            return false
        }

        XposedBridge.log("$TAG: AAudio native hooks installed in $pkg")
        return true
    }

    private external fun nativeInstall(): Int
}

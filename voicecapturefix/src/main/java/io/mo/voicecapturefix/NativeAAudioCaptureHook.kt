package io.mo.voicecapturefix

import com.bytedance.shadowhook.ShadowHook
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native AAudio hooks via shadowhook:
 * - AAudioStreamBuilder_setUsage
 * - AAudioStreamBuilder_setAllowedCapturePolicy
 * - AAudioStreamBuilder_openStream (force ALLOW_CAPTURE_BY_ALL before open)
 * Native OpenSL ES hooks (Oboe OpenSL fallback):
 * - slCreateEngine (inline) -> engine/object/AndroidConfiguration vtable copies
 *   rewriting STREAM_VOICE -> STREAM_MEDIA and VOICE_COMMUNICATION preset -> GENERIC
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

        val rcOpenSL = runCatching { nativeInstallOpenSL() }
            .onFailure {
                XposedBridge.log("$TAG: nativeInstallOpenSL throw: ${it.message}")
                XposedBridge.log(it)
            }
            .getOrDefault(-1)
        XposedBridge.log(
            if (rcOpenSL == 0) "$TAG: OpenSL native hooks installed in $pkg"
            else "$TAG: OpenSL native hooks skipped rc=$rcOpenSL"
        )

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
    private external fun nativeInstallOpenSL(): Int
}

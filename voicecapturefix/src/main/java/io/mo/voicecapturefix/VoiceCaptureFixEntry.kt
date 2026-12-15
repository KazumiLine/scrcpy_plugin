package io.mo.voicecapturefix

import android.app.Application
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed entry: rewrite VoIP playback/routing so scrcpy can capture call audio via
 * `--audio-source=playback` or `--audio-source=output` (REMOTE_SUBMIX).
 */
class VoiceCaptureFixEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    @Volatile private var attachHookInstalled = false

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam?) {
        installApplicationAttachHook()
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName
        if (PackageGate.shouldSkip(pkg)) return
        XposedBridge.log("$TAG: handleLoadPackage $pkg")
        installApplicationAttachHook()
    }

    private fun installApplicationAttachHook() {
        if (attachHookInstalled) return
        synchronized(this) {
            if (attachHookInstalled) return
            attachHookInstalled = true
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "attach",
                Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val appCtx = param.args.firstOrNull() as? Context ?: return
                        val pkg = runCatching { appCtx.packageName ?: "" }.getOrDefault("")
                        if (PackageGate.shouldSkip(pkg)) return
                        if (!PackageGate.tryMarkInstalled()) {
                            XposedBridge.log("$TAG: already installed in process ($pkg)")
                            return
                        }

                        runCatching {
                            CapturePolicyHooks.install(pkg)
                            val nativeOk = NativeAAudioCaptureHook.install(pkg)
                            XposedBridge.log(
                                "$TAG: hooks installed in $pkg java=ok native=$nativeOk"
                            )
                        }.onFailure {
                            XposedBridge.log("$TAG: install failed in $pkg: ${it.message}")
                            XposedBridge.log(it)
                        }
                    }
                }
            )
            XposedBridge.log("$TAG: Application.attach hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: failed to hook Application.attach: ${it.message}")
            XposedBridge.log(it)
        }
    }

    companion object {
        const val TAG = "VoiceCaptureFix"
    }
}

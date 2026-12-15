package io.mo.scrcpy_plugin.xposed

import android.app.Application
import android.content.Context
import io.mo.scrcpy_plugin.xposed.camera.LegacyCamera1Hook
import io.mo.scrcpy_plugin.xposed.camera.LegacyCamera2Hook
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * legacy Xposed API 82 入口。
 *
 * 两条路径：
 *  1. [IXposedHookZygoteInit.initZygote] —— zygote 阶段安装 `Application.attach` hook
 *     这是和 API 101 的 onModuleLoaded 等价的"全局覆盖"路径
 *  2. [IXposedHookLoadPackage.handleLoadPackage] —— per-package 兜底
 *     若 zygote hook 因某种原因没生效，至少用户勾选的 App 还能走这条路
 *
 * 不论哪条路径，都用 [XposedHookGate] 跳过系统命脉；Google App / Lens 仅跳过音频 hook。
 */
class LegacyXposedEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    @Volatile private var attachHookInstalled = false

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam?) {
        installApplicationAttachHook()
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName
        if (XposedHookGate.shouldSkipCameraHooks(pkg) &&
            XposedHookGate.shouldSkipAudioHooks(pkg)
        ) {
            return
        }
        // Always ensure Application.attach is hooked. Previously we returned early
        // when zygote already installed the attach hook — that is correct for the
        // hook itself, but newly-scoped apps still need a cold start after scope
        // changes. Log so we can see LSPosed actually entered the package.
        XposedBridge.log("ScrcpyPlugin-Legacy: handleLoadPackage $pkg")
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
                        if (XposedHookGate.shouldSkipCameraHooks(pkg) &&
                            XposedHookGate.shouldSkipAudioHooks(pkg)
                        ) {
                            return
                        }

                        val ctx = appCtx.applicationContext ?: appCtx
                        runCatching {
                            XBridge.currentPackage = pkg
                            XBridge.pingModuleLoaded(ctx, pkg, api = 82)
                            if (!XposedHookGate.shouldSkipAudioHooks(pkg)) {
                                LegacyAudioRecordHook.install(ctx, pkg)
                                NativeAAudioHook.install(ctx, pkg)
                            }
                            if (!XposedHookGate.shouldSkipCameraHooks(pkg)) {
                                LegacyCamera1Hook.install(ctx, pkg)
                                LegacyCamera2Hook.install(ctx, pkg)
                            }
                            XposedBridge.log(
                                "ScrcpyPlugin-Legacy: hooks installed in $pkg " +
                                    "audio=${!XposedHookGate.shouldSkipAudioHooks(pkg)} " +
                                    "camera=${!XposedHookGate.shouldSkipCameraHooks(pkg)}"
                            )
                        }.onFailure {
                            XposedBridge.log("ScrcpyPlugin-Legacy: install hooks in $pkg failed: ${it.message}")
                            XposedBridge.log(it)
                        }
                    }
                }
            )
            XposedBridge.log("ScrcpyPlugin-Legacy: Application.attach hook installed")
        }.onFailure {
            XposedBridge.log("ScrcpyPlugin-Legacy: failed to hook Application.attach: ${it.message}")
            XposedBridge.log(it)
        }
    }
}

package io.mo.scrcpy_plugin.xposed

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.xposed.camera.Camera1Hook
import io.mo.scrcpy_plugin.xposed.camera.Camera2Hook

/**
 * libxposed API 101 入口：zygote 级 Application.attach hook。
 */
class ScrcpyPluginXposedModule : XposedModule() {

    private companion object {
        const val TAG = "ScrcpyPlugin-X"
    }

    @Volatile private var attachHookInstalled = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        log(
            Log.INFO, TAG,
            "module loaded process=${param.processName} system=${param.isSystemServer} api=$apiVersion"
        )
        installApplicationAttachHook()
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        log(Log.INFO, TAG, "loaded in system_server")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkg = param.packageName ?: return
        if (pkg == Constants.APP_PACKAGE) return
        log(Log.INFO, TAG, "onPackageReady $pkg")
    }

    private fun installApplicationAttachHook() {
        if (attachHookInstalled) return
        synchronized(this) {
            if (attachHookInstalled) return
            attachHookInstalled = true
        }

        val attach = runCatching {
            Application::class.java.getDeclaredMethod("attach", Context::class.java)
        }.onFailure {
            log(Log.WARN, TAG, "find Application.attach failed: ${it.message}", it)
        }.getOrNull() ?: return

        hook(attach)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val result = chain.proceed()
                val appCtx = chain.getArg(0) as? Context ?: return@intercept result
                val pkg = runCatching { appCtx.packageName ?: "" }.getOrDefault("")
                if (XposedHookGate.shouldSkipCameraHooks(pkg) &&
                    XposedHookGate.shouldSkipAudioHooks(pkg)
                ) {
                    return@intercept result
                }

                val ctx = appCtx.applicationContext ?: appCtx
                runCatching {
                    XBridge.currentPackage = pkg
                    XBridge.pingModuleLoaded(ctx, pkg)
                    if (!XposedHookGate.shouldSkipAudioHooks(pkg)) {
                        AudioRecordHook.install(this@ScrcpyPluginXposedModule, ctx, pkg)
                        NativeAAudioHook.install(ctx, pkg)
                    }
                    if (!XposedHookGate.shouldSkipCameraHooks(pkg)) {
                        Camera1Hook.install(this@ScrcpyPluginXposedModule, ctx, pkg)
                        Camera2Hook.install(this@ScrcpyPluginXposedModule, ctx, pkg)
                    }
                    log(
                        Log.INFO, TAG,
                        "hooks installed in $pkg native=${!XposedHookGate.shouldSkipAudioHooks(pkg)} camera=${!XposedHookGate.shouldSkipCameraHooks(pkg)}"
                    )
                }.onFailure {
                    log(Log.WARN, TAG, "install hooks in $pkg failed: ${it.message}", it)
                }
                result
            }
        log(Log.INFO, TAG, "Application.attach hook installed (zygote-level)")
    }
}

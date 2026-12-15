package io.mo.scrcpy_plugin.xposed

import io.mo.scrcpy_plugin.core.Constants
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 防止同一个进程里 API 101 与 legacy API 82 双入口同时生效时重复安装 AudioRecord hook。
 *
 * 同时承载"哪些进程绝不安装 hook"与"哪些进程只跳过音频"的共享名单——zygote 级 hook 会覆盖所有 App，
 * 但系统命脉（systemui / launcher / GMS / 输入法）必须放过音频 hook，否则一个 bug 就是系统级崩。
 *
 * Google Lens 运行在 [com.google.android.googlequicksearchbox]（或独立 [com.google.ar.lens]），
 * 需要相机 hook，因此 GQS 仅列入音频跳过，不阻断 Camera1/2。
 */
object XposedHookGate {
    private val audioHookInstalled = AtomicBoolean(false)

    fun tryMarkAudioHookInstalled(): Boolean =
        audioHookInstalled.compareAndSet(false, true)

    /** 任意进程都不安装 hook（系统命脉）。 */
    fun shouldSkipPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        return pkg in FULL_SKIP_PROCESSES
    }

    /** 跳过 AudioRecord / AAudio hook，但仍可安装相机 hook。 */
    fun shouldSkipAudioHooks(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        if (shouldSkipPackage(pkg)) return true
        return pkg in AUDIO_SKIP_PROCESSES
    }

    /** 相机 hook 跳过名单（与全跳过相同；GQS / Lens 不在此列）。 */
    fun shouldSkipCameraHooks(pkg: String?): Boolean = shouldSkipPackage(pkg)

    private val FULL_SKIP_PROCESSES: Set<String> = setOf(
        // Android 系统进程
        "android",
        "system",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.nfc",
        "com.android.providers.settings",
        "com.android.providers.media.module",
        "com.android.providers.downloads",
        "com.android.providers.contacts",
        "com.android.providers.telephony",
        "com.android.providers.calendar",
        "com.android.shell",
        "com.android.externalstorage",
        "com.android.documentsui",
        "com.android.printspooler",

        // 自己
        Constants.APP_PACKAGE,
    )

    /** 背景系统 / Google 服务：避免 mic fanout 与 loopback EPERM，但允许相机（Lens / Chrome 等）。 */
    private val AUDIO_SKIP_PROCESSES: Set<String> = setOf(
        // Launcher
        "com.android.launcher3",
        "com.miui.home",
        "com.huawei.android.launcher",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.vivo.launcher",
        "com.sec.android.app.launcher",
        "com.realme.launcher",
        "com.google.android.apps.nexuslauncher",

        // GMS / Google（含 Google App / Lens 宿主进程）
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.gms.unstable",
        "com.android.vending",
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.wallpaper",
        "com.android.wallpaper",
        "com.android.wallpaperbackup",
        "com.android.wallpapercropper",
        "com.android.wallpaper.livepicker",
        "com.android.inputmethod.latin",

        // 输入法
        "com.baidu.input",
        "com.sohu.inputmethod.sogou",
        "com.iflytek.inputmethod",
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
    )
}

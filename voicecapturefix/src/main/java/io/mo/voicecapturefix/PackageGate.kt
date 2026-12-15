package io.mo.voicecapturefix

import java.util.concurrent.atomic.AtomicBoolean

object PackageGate {
    private val installed = AtomicBoolean(false)

    fun tryMarkInstalled(): Boolean = installed.compareAndSet(false, true)

    fun shouldSkip(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return true
        return pkg in PROTECTED
    }

    private val PROTECTED: Set<String> = setOf(
        "android",
        "system",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.shell",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.android.vending",
        "io.mo.voicecapturefix",
        "io.mo.scrcpy_plugin",
    )
}

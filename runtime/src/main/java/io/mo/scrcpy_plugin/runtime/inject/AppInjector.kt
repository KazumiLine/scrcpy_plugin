package io.mo.scrcpy_plugin.runtime.inject

import io.mo.scrcpy_plugin.runtime.RuntimeLog

/**
 * Per-app wrap.<package> + LD_PRELOAD for mic verification APKs.
 * cameraserver uses ptrace inject via [io.mo.scrcpy_plugin.runtime.AgentLauncher].
 */
object AppInjector {
    private const val WRAP_SCRIPT = "/data/local/tmp/scrcpy-plugin/wrap.sh"

    /** Mic detector apps still need in-process audio hooks until audioserver hook exists. */
    val MIC_VERIFY_PACKAGES = listOf(
        "io.mo.glassmic.micdetector",
        "io.mo.scrcpy_plugin.cameradetector",
    )

    fun enableWrap() {
        for (pkg in MIC_VERIFY_PACKAGES) {
            val rc = shell("setprop wrap.$pkg $WRAP_SCRIPT")
            RuntimeLog.i("Inject", "wrap.$pkg -> $WRAP_SCRIPT (rc=$rc)")
        }
    }

    fun disableWrap() {
        for (pkg in MIC_VERIFY_PACKAGES) {
            shell("setprop wrap.$pkg \"\"")
        }
    }

    private fun shell(cmd: String): Int {
        return runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            p.waitFor()
        }.getOrDefault(-1)
    }
}

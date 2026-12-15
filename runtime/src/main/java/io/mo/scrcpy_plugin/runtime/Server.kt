package io.mo.scrcpy_plugin.runtime

import android.os.Looper
import kotlin.concurrent.thread

/**
 * scrcpy-style push-and-run entry (no APK / LSPosed).
 *
 *   CLASSPATH=/data/local/tmp/scrcpy-plugin/scrcpy-plugin-server.jar \
 *     app_process / io.mo.scrcpy_plugin.runtime.Server demo=true
 */
object Server {

    @JvmStatic
    fun main(args: Array<String>) {
        Looper.prepareMainLooper()
        val config = parseArgs(args)
        RuntimeLog.i("Server", "scrcpy-plugin runtime starting demo=${config.demoMode}")

        val session = RuntimeSession(config)
        session.start()

        thread(name = "runtime-stats", isDaemon = true) {
            while (!Thread.currentThread().isInterrupted) {
                Thread.sleep(10_000)
                RuntimeLog.i("Stats", session.statsLine())
            }
        }

        Looper.loop()
    }

    private fun parseArgs(args: Array<String>): RuntimeConfig {
        var demo = false
        var inject = true
        var watch: Boolean? = null
        var deviceDir = RuntimeConfig.DEVICE_DIR
        for (arg in args) {
            when {
                arg == "demo=true" -> demo = true
                arg == "demo=false" -> demo = false
                arg == "inject=false" -> inject = false
                arg == "inject=true" -> inject = true
                arg == "watch=true" -> watch = true
                arg == "watch=false" -> watch = false
                arg.startsWith("dir=") -> deviceDir = arg.removePrefix("dir=")
            }
        }
        return RuntimeConfig(
            demoMode = demo,
            enableInject = inject,
            watchProcesses = watch ?: inject,
            deviceDir = deviceDir
        )
    }
}

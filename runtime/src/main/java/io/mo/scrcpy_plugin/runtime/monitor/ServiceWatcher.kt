package io.mo.scrcpy_plugin.runtime.monitor

import io.mo.scrcpy_plugin.runtime.AgentLauncher
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import java.io.File

object ServiceWatcher {
    /** Global camera redirect — inject cameraserver only. */
    private val INJECT_TARGETS = listOf("cameraserver")

    fun runLoop(deviceDir: String) {
        val seen = mutableMapOf<String, Int>()
        RuntimeLog.i("Monitor", "watching ${INJECT_TARGETS.joinToString()}")
        while (!Thread.currentThread().isInterrupted) {
            for (name in INJECT_TARGETS) {
                val pid = findPid(name)
                if (pid <= 0) continue
                val prev = seen[name]
                if (prev != null && prev != pid) {
                    AgentLauncher.clearInjected(prev)
                }
                if (prev == null || prev != pid) {
                    seen[name] = pid
                    RuntimeLog.i("Monitor", "$name pid=$pid (new or restarted)")
                    AgentLauncher.tryInject(deviceDir, pid, name)
                }
            }
            Thread.sleep(2_000)
        }
    }

    private fun findPid(processName: String): Int {
        val proc = File("/proc")
        val dirs = proc.listFiles() ?: return -1
        for (dir in dirs) {
            if (!dir.name.all { it.isDigit() }) continue
            val cmdline = File(dir, "cmdline").readText().trim('\u0000')
            if (cmdline == processName ||
                cmdline.startsWith("$processName ") ||
                cmdline.endsWith("/$processName")
            ) {
                return dir.name.toIntOrNull() ?: -1
            }
        }
        return -1
    }
}

package io.mo.scrcpy_plugin.runtime

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

object AgentLauncher {
    fun version(): String = "runtime-agent/ptrace"

    /** cameraserver can dlopen libs here (system_lib_file SELinux label). */
    private const val AGENT_DIR = "/data/misc/scrcpy-plugin"

    private val injected = ConcurrentHashMap.newKeySet<Int>()

    /** ptrace + remote dlopen into system daemons (e.g. cameraserver). */
    fun tryInject(deviceDir: String, pid: Int, processName: String): Boolean {
        if (pid <= 0) return false
        if (!injected.add(pid)) return true

        val injector = "$AGENT_DIR/injector"
        val lib = "$AGENT_DIR/libagent.so"
        val cmd = arrayOf(injector, pid.toString(), lib)
        return try {
            val proc = Runtime.getRuntime().exec(cmd)
            val err = BufferedReader(InputStreamReader(proc.errorStream)).readText()
            val rc = proc.waitFor()
            if (rc == 0) {
                RuntimeLog.i("Agent", "inject OK $processName pid=$pid")
                true
            } else {
                injected.remove(pid)
                RuntimeLog.w("Agent", "inject FAIL $processName pid=$pid rc=$rc $err")
                false
            }
        } catch (e: Exception) {
            injected.remove(pid)
            RuntimeLog.w("Agent", "inject error $processName pid=$pid: ${e.message}")
            false
        }
    }

    fun clearInjected(pid: Int) {
        injected.remove(pid)
    }
}

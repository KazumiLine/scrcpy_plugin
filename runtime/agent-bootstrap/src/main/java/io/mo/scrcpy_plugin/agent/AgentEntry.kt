package io.mo.scrcpy_plugin.agent

import android.content.Context
import android.util.Log

object AgentEntry {
    private const val TAG = "ScrcpyAgent"

    @JvmStatic
    fun install(context: Context) {
        Log.i(TAG, "AgentEntry.install pkg=${context.packageName}")
        if (!context.packageName.contains("cameradetector")) return
        Camera2Agent.install(context.applicationContext ?: context)
    }
}

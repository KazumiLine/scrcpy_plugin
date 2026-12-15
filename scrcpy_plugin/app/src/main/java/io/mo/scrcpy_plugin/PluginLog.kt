package io.mo.scrcpy_plugin

import android.content.Context
import android.util.Log

object PluginLog {
    const val TAG_PREFIX = "ScrcpyPlugin/"

    fun init(context: Context) {}

    fun b(tag: String, msg: () -> String) {
        Log.i(TAG_PREFIX + tag, msg())
    }
}

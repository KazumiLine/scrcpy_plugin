package io.mo.scrcpy_plugin.runtime

import android.util.Log

object RuntimeLog {
    private const val PREFIX = "ScrcpyRuntime/"

    fun i(tag: String, msg: String) {
        Log.i(PREFIX + tag, msg)
    }

    fun w(tag: String, msg: String) {
        Log.w(PREFIX + tag, msg)
    }

    fun d(tag: String, msg: String) {
        Log.d(PREFIX + tag, msg)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        if (t != null) Log.e(PREFIX + tag, msg, t) else Log.e(PREFIX + tag, msg)
    }
}

package io.mo.scrcpy_plugin.agent

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.os.Handler
import android.util.Log
import android.view.Surface
import top.canyie.pine.Pine
import top.canyie.pine.callback.MethodHook
import java.lang.reflect.Method

object Camera2Agent {
    private const val TAG = "ScrcpyAgent/Cam2"
    private val virtual = VirtualSurfaceHolder()
    @Volatile private var decoder: VideoFrameDecoder? = null
    @Volatile private var ctx: Context? = null

    fun install(context: Context) {
        if (ctx != null) return
        if (!context.packageName.contains("cameradetector")) return
        ctx = context
        runCatching {
            Pine.ensureInitialized()
        }.onFailure { Log.w(TAG, "Pine init: $it"); return }
        hookCreateCaptureSessionList()
        Log.i(TAG, "installed")
    }

    private const val AGENT_DIR = "/data/local/tmp/scrcpy-plugin"

    private fun hookCreateCaptureSessionList() {
        val clazz = Class.forName("android.hardware.camera2.impl.CameraDeviceImpl")
        val m: Method = clazz.getDeclaredMethod(
            "createCaptureSession",
            List::class.java,
            CameraCaptureSession.StateCallback::class.java,
            Handler::class.java
        )
        Pine.hook(m, object : MethodHook() {
            override fun beforeCall(callFrame: Pine.CallFrame) {
                @Suppress("UNCHECKED_CAST")
                val outs = callFrame.args[0] as? List<*> ?: return
                val surfaces = outs.mapNotNull { it as? Surface }
                val preview = surfaces.firstOrNull() ?: return
                startDecoder(preview)
                callFrame.args[0] = listOf(virtual.ensure())
                Log.i(TAG, "createCaptureSession → nullSurface preview=$preview")
            }
        })
    }

    private fun startDecoder(surface: Surface) {
        val c = ctx ?: return
        synchronized(this) {
            decoder?.stop()
            val reader = VideoFanoutReader()
            decoder = VideoFrameDecoder(reader, outputSurface = surface).also { it.start() }
        }
        EventEmitter.cameraOpen(c.packageName)
        Log.i(TAG, "decoder started for $surface")
    }
}

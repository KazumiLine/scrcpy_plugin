package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified camera injection lifecycle: stop-before-start, surface validity, finally release.
 */
object CameraInjectionSession {

    private const val TAG = "ScrcpyPlugin-Inject"

    private val lock = Any()
    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var boundOutputs: InjectionOutputs? = null
    @Volatile private var nv21HubListener: SharedVideoFrameHub.Nv21Listener? = null
    private val nv21CallbackRef = AtomicReference<((ByteArray, Int, Int) -> Unit)?>(null)

    fun configure(ctx: Context, pkg: String) {
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg
    }

    /** Stop → bind → start (xCam stopCurrentInjection pattern). */
    fun restart(outputs: InjectionOutputs) {
        val ctx = appCtx ?: return
        if (!CameraInjectGate.shouldInject(ctx, callerPkg)) {
            stop()
            return
        }
        synchronized(lock) {
            boundOutputs = outputs
            SharedVideoFrameHub.restart(ctx, outputs) {
                CameraInjectGate.isProcessForeground(ctx)
            }
            rebindNv21Listener()
            Log.i(outputs.tag, "injection session restarted")
        }
    }

    fun stop() {
        synchronized(lock) {
            nv21HubListener?.let { SharedVideoFrameHub.removeNv21Listener(it) }
            nv21HubListener = null
            SharedVideoFrameHub.stop()
            boundOutputs = null
            Log.i(TAG, "injection session stopped")
        }
    }

    fun onSurfaceInvalid(surface: Surface) {
        synchronized(lock) {
            val out = boundOutputs ?: return
            val preview = out.previewSurface
            val records = out.recordSurfaces.filter { it !== surface && it.isValid }
            val updated = out.copy(
                previewSurface = if (preview === surface) null else preview,
                recordSurfaces = records
            )
            if (updated.hasSurfaceOutputs || updated.needsBufferDecode) {
                restart(updated)
            } else {
                stop()
            }
        }
    }

    /** Register NV21 consumer without restarting when hub already runs buffer path. */
    fun setNv21Callback(callback: ((ByteArray, Int, Int) -> Unit)?) {
        nv21CallbackRef.set(callback)
        rebindNv21Listener()
    }

    private fun rebindNv21Listener() {
        nv21HubListener?.let { SharedVideoFrameHub.removeNv21Listener(it) }
        nv21HubListener = null
        val cb = nv21CallbackRef.get() ?: return
        nv21HubListener = SharedVideoFrameHub.addNv21Listener("session-nv21") { data, w, h ->
            cb(data, w, h)
        }
    }

    fun isRunning(): Boolean = SharedVideoFrameHub.isRunning()

    fun latestNv21Copy(): ByteArray? = SharedVideoFrameHub.latestNv21Copy()
}

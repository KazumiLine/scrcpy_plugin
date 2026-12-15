package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.util.Log
import android.view.Surface
import io.mo.scrcpy_plugin.xposed.camera.gl.GlNv21Renderer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Feeds NV21 frames from [SharedVideoFrameHub] buffer decode to preview/record surfaces.
 */
object GlNv21CompositorBridge {

    private const val TAG = "ScrcpyPlugin-Nv21Bridge"

    private val lock = Any()
    @Volatile private var renderer: GlNv21Renderer? = null
    @Volatile private var hubListener: SharedVideoFrameHub.Nv21Listener? = null
    private val active = AtomicBoolean(false)

    fun bind(outputs: InjectionOutputs, tag: String) {
        synchronized(lock) {
            releaseLocked()
            val targets = buildList {
                outputs.previewSurface?.takeIf { it.isValid }?.let {
                    add(GlNv21Renderer.OutputTarget(it, monotonicPts = false))
                }
                for (rec in outputs.recordSurfaces) {
                    if (rec.isValid) {
                        add(GlNv21Renderer.OutputTarget(rec, monotonicPts = true))
                    }
                }
            }
            if (targets.isEmpty()) return

            val rend = GlNv21Renderer { invalid ->
                Log.i(tag, "nv21 bridge surface invalid: $invalid")
                CameraInjectionSession.onSurfaceInvalid(invalid)
            }
            renderer = rend
            rend.setOutputs(targets)
            rend.start()
            active.set(true)

            hubListener = SharedVideoFrameHub.addNv21Listener("nv21-bridge") { nv21, w, h ->
                rend.drawNv21(nv21, w, h)
            }
            Log.i(tag, "nv21 bridge bound (${targets.size} surfaces)")
        }
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        active.set(false)
        hubListener?.let { SharedVideoFrameHub.removeNv21Listener(it) }
        hubListener = null
        renderer?.stop()
        renderer = null
    }
}

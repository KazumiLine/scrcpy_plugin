package io.mo.scrcpy_plugin.xposed.camera

import android.graphics.SurfaceTexture
import android.view.Surface

/**
 * Dummy surface that absorbs real camera hardware output so the app's
 * real preview/reader surfaces can be fed from the virtual decoder instead.
 */
class VirtualSurfaceHolder {
    @Volatile private var texture: SurfaceTexture? = null
    @Volatile var surface: Surface? = null
        private set

    fun ensure(): Surface {
        surface?.let { return it }
        synchronized(this) {
            surface?.let { return it }
            val tex = SurfaceTexture(15)
            texture = tex
            val s = Surface(tex)
            surface = s
            return s
        }
    }

    fun reset() {
        synchronized(this) {
            runCatching { surface?.release() }
            runCatching { texture?.release() }
            surface = null
            texture = null
        }
    }
}

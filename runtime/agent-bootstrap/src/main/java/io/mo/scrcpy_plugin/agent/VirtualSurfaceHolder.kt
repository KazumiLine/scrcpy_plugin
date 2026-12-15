package io.mo.scrcpy_plugin.agent

import android.graphics.SurfaceTexture
import android.view.Surface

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
}

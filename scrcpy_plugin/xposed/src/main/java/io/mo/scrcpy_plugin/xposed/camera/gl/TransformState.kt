package io.mo.scrcpy_plugin.xposed.camera.gl

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Runtime video transform (rotation / mirror / scale mode). */
object TransformState {
    private val rotation = AtomicInteger(0)
    private val mirrored = AtomicBoolean(false)

    fun rotationDegrees(): Int = rotation.get()
    fun isMirrored(): Boolean = mirrored.get()

    fun setRotation(degrees: Int) {
        rotation.set(when ((degrees % 360 + 360) % 360) {
            90, 180, 270 -> degrees
            else -> 0
        })
    }

    fun setMirrored(mirror: Boolean) {
        mirrored.set(mirror)
    }
}

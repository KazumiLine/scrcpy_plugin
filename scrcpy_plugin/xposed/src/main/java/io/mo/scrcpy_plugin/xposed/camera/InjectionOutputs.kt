package io.mo.scrcpy_plugin.xposed.camera

import android.view.Surface

/** Describes where decoded uplink frames should be delivered. */
data class InjectionOutputs(
    val previewSurface: Surface? = null,
    val recordSurfaces: List<Surface> = emptyList(),
    val imageReader: ImageReaderOutput? = null,
    val needNv21: Boolean = false,
    val tag: String = "ScrcpyPlugin-Inject"
) {
    val hasSurfaceOutputs: Boolean
        get() = (previewSurface?.isValid == true) || recordSurfaces.any { it.isValid }

    val needsBufferDecode: Boolean
        get() = needNv21 || imageReader != null

    data class ImageReaderOutput(
        val surface: Surface,
        val width: Int,
        val height: Int,
        val format: Int
    )
}

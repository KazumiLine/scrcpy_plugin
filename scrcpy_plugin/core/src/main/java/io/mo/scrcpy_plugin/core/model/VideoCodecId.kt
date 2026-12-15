package io.mo.scrcpy_plugin.core.model

/**
 * scrcpy video codec ids (ASCII fourcc as big-endian u32).
 * See https://github.com/Genymobile/scrcpy/blob/master/doc/develop.md
 */
enum class VideoCodecId(val id: Int, val mimeType: String) {
    H264(0x68323634, "video/avc"),   // "h264"
    H265(0x68323635, "video/hevc"),  // "h265"
    AV1(0x00617631, "video/av01");   // "av1"

    companion object {
        fun fromId(id: Int): VideoCodecId? = entries.firstOrNull { it.id == id }

        fun fromName(name: String): VideoCodecId? = when (name.lowercase()) {
            "h264", "avc" -> H264
            "h265", "hevc" -> H265
            "av1" -> AV1
            else -> null
        }
    }
}

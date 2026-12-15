package io.mo.scrcpy_plugin.core.model

/**
 * scrcpy video stream framing (PC → device uplink, direction reversed).
 *
 * Handshake: 12-byte codec meta = codec_id(u32 BE) + width(u32 BE) + height(u32 BE)
 * Then media packets: 12-byte frame header + payload
 *
 * Frame header (scrcpy 4.x style):
 *   bit 63: session packet flag
 *   bit 62: config packet (SPS/PPS/VPS)
 *   bit 61: keyframe
 *   bits 0-60: PTS (nanoseconds, scrcpy uplink)
 *   bytes 8-11: payload size (u32 BE) for media; width/height for session
 */
data class ScrcpyVideoCodecMeta(
    val codec: VideoCodecId,
    val width: Int,
    val height: Int
) {
    fun toBytes(): ByteArray {
        val out = ByteArray(12)
        writeU32Be(out, 0, codec.id)
        writeU32Be(out, 4, width)
        writeU32Be(out, 8, height)
        return out
    }

    companion object {
        fun parse(buf: ByteArray, offset: Int = 0): ScrcpyVideoCodecMeta? {
            if (buf.size - offset < 12) return null
            val id = readU32Be(buf, offset)
            val codec = VideoCodecId.fromId(id) ?: return null
            val w = readU32Be(buf, offset + 4)
            val h = readU32Be(buf, offset + 8)
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null
            return ScrcpyVideoCodecMeta(codec, w, h)
        }
    }
}

sealed class ScrcpyVideoFrame {
    data class Media(
        val isConfig: Boolean,
        val isKeyFrame: Boolean,
        val pts: Long,
        val payload: ByteArray
    ) : ScrcpyVideoFrame() {
        fun headerBytes(): ByteArray {
            val out = ByteArray(HEADER_SIZE)
            var flags = pts and PTS_MASK
            if (isConfig) flags = flags or FLAG_CONFIG
            if (isKeyFrame) flags = flags or FLAG_KEY_FRAME
            writeU64Be(out, 0, flags)
            writeU32Be(out, 8, payload.size)
            return out
        }

        fun toWireBytes(): ByteArray = headerBytes() + payload

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Media) return false
            return isConfig == other.isConfig &&
                isKeyFrame == other.isKeyFrame &&
                pts == other.pts &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var r = isConfig.hashCode()
            r = 31 * r + isKeyFrame.hashCode()
            r = 31 * r + pts.hashCode()
            r = 31 * r + payload.contentHashCode()
            return r
        }
    }

    data class Session(val width: Int, val height: Int) : ScrcpyVideoFrame() {
        fun toWireBytes(): ByteArray {
            val out = ByteArray(HEADER_SIZE)
            writeU64Be(out, 0, FLAG_SESSION)
            writeU32Be(out, 4, width)
            writeU32Be(out, 8, height)
            return out
        }
    }

    companion object {
        const val HEADER_SIZE = 12
        const val FLAG_CONFIG = 1L shl 62
        const val FLAG_KEY_FRAME = 1L shl 61
        const val FLAG_SESSION = 1L shl 63
        const val PTS_MASK = (1L shl 61) - 1
        const val MAX_PACKET_BYTES = 4_000_000

        fun parseHeaderAndSize(buf: ByteArray, offset: Int = 0): ParsedHeader? {
            if (buf.size - offset < HEADER_SIZE) return null
            val ptsFlags = readU64Be(buf, offset)
            if ((ptsFlags and FLAG_SESSION) != 0L) {
                val w = readU32Be(buf, offset + 4)
                val h = readU32Be(buf, offset + 8)
                return ParsedHeader.Session(w, h)
            }
            val size = readU32Be(buf, offset + 8)
            if (size <= 0 || size > MAX_PACKET_BYTES) return null
            return ParsedHeader.Media(
                isConfig = (ptsFlags and FLAG_CONFIG) != 0L,
                isKeyFrame = (ptsFlags and FLAG_KEY_FRAME) != 0L,
                pts = ptsFlags and PTS_MASK,
                size = size
            )
        }
    }

    sealed class ParsedHeader {
        data class Media(
            val isConfig: Boolean,
            val isKeyFrame: Boolean,
            val pts: Long,
            val size: Int
        ) : ParsedHeader()

        data class Session(val width: Int, val height: Int) : ParsedHeader()
    }
}

internal fun writeU32Be(buf: ByteArray, offset: Int, value: Int) {
    buf[offset] = (value ushr 24).toByte()
    buf[offset + 1] = (value ushr 16).toByte()
    buf[offset + 2] = (value ushr 8).toByte()
    buf[offset + 3] = value.toByte()
}

internal fun writeU64Be(buf: ByteArray, offset: Int, value: Long) {
    buf[offset] = (value ushr 56).toByte()
    buf[offset + 1] = (value ushr 48).toByte()
    buf[offset + 2] = (value ushr 40).toByte()
    buf[offset + 3] = (value ushr 32).toByte()
    buf[offset + 4] = (value ushr 24).toByte()
    buf[offset + 5] = (value ushr 16).toByte()
    buf[offset + 6] = (value ushr 8).toByte()
    buf[offset + 7] = value.toByte()
}

internal fun readU32Be(buf: ByteArray, offset: Int): Int =
    ((buf[offset].toInt() and 0xFF) shl 24) or
        ((buf[offset + 1].toInt() and 0xFF) shl 16) or
        ((buf[offset + 2].toInt() and 0xFF) shl 8) or
        (buf[offset + 3].toInt() and 0xFF)

internal fun readU64Be(buf: ByteArray, offset: Int): Long =
    ((buf[offset].toLong() and 0xFF) shl 56) or
        ((buf[offset + 1].toLong() and 0xFF) shl 48) or
        ((buf[offset + 2].toLong() and 0xFF) shl 40) or
        ((buf[offset + 3].toLong() and 0xFF) shl 32) or
        ((buf[offset + 4].toLong() and 0xFF) shl 24) or
        ((buf[offset + 5].toLong() and 0xFF) shl 16) or
        ((buf[offset + 6].toLong() and 0xFF) shl 8) or
        (buf[offset + 7].toLong() and 0xFF)

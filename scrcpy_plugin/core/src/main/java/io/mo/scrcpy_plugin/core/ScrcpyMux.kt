package io.mo.scrcpy_plugin.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Multiplexed stream + event transport (v2).
 *
 * PC connects, sends magic [SCP\x02], then all frames are:
 *   [u8 type][u32 BE length][payload]
 *
 * Mic uplink (27184): TYPE_STREAM = Opus packet; TYPE_CTRL = JSON status.get
 * Video uplink (27185): TYPE_STREAM = codec meta or frame packet; TYPE_CTRL = JSON
 * Device → PC: TYPE_EVENT / TYPE_STATUS carry JSON bodies.
 */
object ScrcpyMux {
    val MAGIC: ByteArray = byteArrayOf(0x53, 0x43, 0x50, 0x02) // "SCP2"

    const val TYPE_STREAM: Byte = 0x01
    const val TYPE_CTRL: Byte = 0x02
    const val TYPE_EVENT: Byte = 0x80.toByte()
    const val TYPE_STATUS: Byte = 0x81.toByte()

    const val MAX_PAYLOAD_BYTES = 4_000_000

    fun writeFrame(out: DataOutputStream, type: Byte, payload: ByteArray) {
        require(payload.size in 0..MAX_PAYLOAD_BYTES) { "payload size ${payload.size}" }
        synchronized(out) {
            out.writeByte(type.toInt())
            out.writeInt(payload.size)
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }
    }

    fun readMagic(input: DataInputStream): Boolean {
        val magic = ByteArray(MAGIC.size)
        readFully(input, magic)
        return magic.contentEquals(MAGIC)
    }

    fun readFrame(input: DataInputStream): Pair<Byte, ByteArray>? {
        val type = try {
            input.readByte()
        } catch (_: IOException) {
            return null
        }
        val size = input.readInt()
        if (size < 0 || size > MAX_PAYLOAD_BYTES) {
            throw IOException("invalid mux payload size=$size")
        }
        val payload = ByteArray(size)
        if (size > 0) {
            readFully(input, payload)
        }
        return type to payload
    }

    fun readFully(input: DataInputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("EOF")
            off += n
        }
    }
}

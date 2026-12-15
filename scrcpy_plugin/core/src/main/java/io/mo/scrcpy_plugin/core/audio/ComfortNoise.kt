package io.mo.scrcpy_plugin.core.audio

import java.nio.ByteBuffer
import kotlin.random.Random

object ComfortNoise {
    const val AMPLITUDE = 8

    fun sample(): Int = Random.nextInt(-AMPLITUDE, AMPLITUDE + 1)

    fun fillBytes(buf: ByteArray, offset: Int, size: Int) {
        var i = offset
        val lastPair = offset + size - 1
        while (i < lastPair) {
            val s = sample()
            buf[i] = (s and 0xFF).toByte()
            buf[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        if (i < offset + size) buf[i] = 0
    }

    fun fillShorts(buf: ShortArray, offset: Int, count: Int) {
        for (i in 0 until count) buf[offset + i] = sample().toShort()
    }

    fun fillFloats(buf: FloatArray, offset: Int, count: Int) {
        for (i in 0 until count) buf[offset + i] = sample() / 32768f
    }

    fun fillFloatBytes(buf: ByteArray, offset: Int, size: Int) {
        var i = offset
        val end = offset + size
        while (i + 3 < end) {
            val bits = java.lang.Float.floatToIntBits(sample() / 32768f)
            buf[i] = (bits and 0xFF).toByte()
            buf[i + 1] = ((bits shr 8) and 0xFF).toByte()
            buf[i + 2] = ((bits shr 16) and 0xFF).toByte()
            buf[i + 3] = ((bits shr 24) and 0xFF).toByte()
            i += 4
        }
        while (i < end) {
            buf[i] = 0
            i++
        }
    }

    fun putPcm16(buf: ByteBuffer, size: Int) {
        var written = 0
        while (written + 1 < size) {
            val s = sample()
            buf.put((s and 0xFF).toByte())
            buf.put(((s shr 8) and 0xFF).toByte())
            written += 2
        }
        while (written < size) {
            buf.put(0.toByte())
            written++
        }
    }

    fun putFloat32(buf: ByteBuffer, size: Int) {
        var written = 0
        while (written + 3 < size) {
            val bits = java.lang.Float.floatToIntBits(sample() / 32768f)
            buf.put((bits and 0xFF).toByte())
            buf.put(((bits shr 8) and 0xFF).toByte())
            buf.put(((bits shr 16) and 0xFF).toByte())
            buf.put(((bits shr 24) and 0xFF).toByte())
            written += 4
        }
        while (written < size) {
            buf.put(0.toByte())
            written++
        }
    }
}

package io.mo.scrcpy_plugin.audio

import io.mo.scrcpy_plugin.core.audio.ComfortNoise
import io.mo.scrcpy_plugin.core.model.SourceType
import java.nio.ByteBuffer

interface AudioSourceProvider {
    val type: SourceType
    suspend fun read(out: ByteBuffer, sampleRate: Int, channels: Int): Int
    fun positionMs(): Long = 0L
    fun durationMs(): Long = 0L
    fun reset() {}
    fun release() {}
}

object ComfortNoiseSource : AudioSourceProvider {
    override val type = SourceType.SILENCE

    override suspend fun read(out: ByteBuffer, sampleRate: Int, channels: Int): Int {
        val n = out.remaining()
        ComfortNoise.putPcm16(out, n)
        return n
    }
}

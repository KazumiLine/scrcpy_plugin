package io.mo.scrcpy_plugin.audio

import io.mo.scrcpy_plugin.core.model.SourceType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Continuous sine PCM16 LE @ 48 kHz mono for injection tests (e.g. 400 Hz).
 */
class TonePcmSource(
    frequencyHz: Float,
    private val amplitude: Float = 0.55f
) : AudioSourceProvider {

    override val type = SourceType.FILE

    private val freq = frequencyHz.coerceIn(20f, 12_000f)
    private var phase = 0.0

    override suspend fun read(out: ByteBuffer, sampleRate: Int, channels: Int): Int {
        val sr = sampleRate.coerceAtLeast(8_000)
        val ch = channels.coerceAtLeast(1)
        val bytesPerFrame = 2 * ch
        var n = out.remaining()
        n -= n % bytesPerFrame
        if (n <= 0) return 0
        val frames = n / bytesPerFrame
        val order = out.order()
        out.order(ByteOrder.LITTLE_ENDIAN)
        val twoPiF = 2.0 * PI * freq / sr
        val amp = (amplitude.coerceIn(0.01f, 0.9f) * Short.MAX_VALUE).toInt()
        for (i in 0 until frames) {
            val s = (sin(phase) * amp).toInt().toShort()
            phase += twoPiF
            if (phase > 2.0 * PI) phase -= 2.0 * PI
            repeat(ch) { out.putShort(s) }
        }
        out.order(order)
        return n
    }
}

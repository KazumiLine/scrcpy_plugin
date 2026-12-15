package io.mo.scrcpy_plugin.audio

internal class Pcm16Converter(
    private val sourceSampleRate: Int,
    private val sourceChannels: Int,
    private val targetSampleRate: Int,
    private val targetChannels: Int
) {
    private var pending = ShortArray(0)
    private var sourcePosition = 0.0

    fun convert(bytes: ByteArray): ByteArray {
        if (sourceSampleRate == targetSampleRate && sourceChannels == targetChannels) return bytes
        append(bytes)
        if (pending.isEmpty()) return ByteArray(0)
        val step = sourceSampleRate.toDouble() / targetSampleRate.toDouble()
        val frames = ArrayList<ShortArray>(pending.size / sourceChannels)
        while (sourcePosition < frameCount()) {
            frames += mixFrame(sourcePosition.toInt())
            sourcePosition += step
        }
        trimConsumedSourceFrames()
        if (frames.isEmpty()) return ByteArray(0)
        val out = ByteArray(frames.size * targetChannels * 2)
        var offset = 0
        frames.forEach { frame ->
            frame.forEach { sample ->
                out[offset++] = (sample.toInt() and 0xFF).toByte()
                out[offset++] = ((sample.toInt() ushr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun append(bytes: ByteArray) {
        val samplesToAdd = bytes.size / 2
        if (samplesToAdd <= 0) return
        val combined = ShortArray(pending.size + samplesToAdd)
        pending.copyInto(combined)
        var src = 0
        var dst = pending.size
        while (src + 1 < bytes.size) {
            val lo = bytes[src].toInt() and 0xFF
            val hi = bytes[src + 1].toInt() and 0xFF
            combined[dst++] = ((hi shl 8) or lo).toShort()
            src += 2
        }
        pending = combined
    }

    private fun frameCount(): Int = pending.size / sourceChannels

    private fun mixFrame(frameIndex: Int): ShortArray {
        val base = frameIndex * sourceChannels
        return ShortArray(targetChannels) { channel ->
            when {
                sourceChannels == 1 -> pending.getOrElse(base) { 0 }
                targetChannels == 1 -> {
                    val left = pending.getOrElse(base) { 0 }.toInt()
                    val right = pending.getOrElse(base + 1) { 0 }.toInt()
                    ((left + right) / 2).toShort()
                }
                channel < sourceChannels -> pending.getOrElse(base + channel) { 0 }
                else -> 0
            }
        }
    }

    private fun trimConsumedSourceFrames() {
        val frames = frameCount()
        val consumed = sourcePosition.toInt().coerceAtMost(frames)
        if (consumed <= 0) return
        val consumedSamples = consumed * sourceChannels
        pending = pending.copyOfRange(consumedSamples, pending.size)
        sourcePosition -= consumed
    }
}

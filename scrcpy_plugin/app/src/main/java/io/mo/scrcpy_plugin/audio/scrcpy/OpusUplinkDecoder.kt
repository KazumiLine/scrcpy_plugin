package io.mo.scrcpy_plugin.audio.scrcpy

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.Constants
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * MediaCodec Opus decoder → mono PCM16 LE @ 48 kHz (publisher master clock).
 *
 * Decoder output format varies by device (PCM16 vs FLOAT, 1 vs 2 channels).
 * Always normalize before [onPcmMono].
 */
class OpusUplinkDecoder(
    private val onPcmMono: (ByteArray) -> Unit
) {
    private var decoder: MediaCodec? = null
    private var presentationTimeUs = 0L
    @Volatile private var outChannels = Constants.SCRCPY_UPLINK_CHANNELS
    @Volatile private var outEncoding = AudioFormat.ENCODING_PCM_16BIT
    @Volatile private var formatLogged = false

    fun start() {
        if (decoder != null) return
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            Constants.SCRCPY_UPLINK_SAMPLE_RATE,
            Constants.SCRCPY_UPLINK_CHANNELS
        )

        // OpusHead: stereo 48kHz（与 PR #6439 一致）
        val opusHead = byteArrayOf(
            0x4F, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64, // "OpusHead"
            0x01, // version
            0x02, // channels = 2
            0x38, 0x01, // pre-skip = 312
            0x80.toByte(), 0xBB.toByte(), 0x00, 0x00, // sample rate 48000 LE
            0x00, 0x00, // output gain
            0x00 // channel mapping family
        )
        format.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))

        val csd1 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd1.putLong(6_500_000L) // pre-skip ns
        csd1.flip()
        format.setByteBuffer("csd-1", csd1)

        val csd2 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        csd2.putLong(80_000_000L) // seek pre-roll 80ms
        csd2.flip()
        format.setByteBuffer("csd-2", csd2)

        codec.configure(format, null, null, 0)
        codec.start()
        decoder = codec
        presentationTimeUs = 0L
        formatLogged = false
        PluginLog.b("ScrcpyUplink") { "Opus decoder started" }
    }

    fun feed(opusPacket: ByteArray) {
        val codec = decoder ?: return
        val inputIndex = codec.dequeueInputBuffer(10_000)
        if (inputIndex < 0) {
            PluginLog.b("ScrcpyUplink") { "decoder input buffer unavailable" }
            return
        }
        val input = codec.getInputBuffer(inputIndex) ?: return
        input.clear()
        if (opusPacket.size > input.capacity()) {
            PluginLog.b("ScrcpyUplink") { "packet too large: ${opusPacket.size}" }
            codec.queueInputBuffer(inputIndex, 0, 0, presentationTimeUs, 0)
            return
        }
        input.put(opusPacket)
        codec.queueInputBuffer(inputIndex, 0, opusPacket.size, presentationTimeUs, 0)
        presentationTimeUs += 20_000 // 20ms frames

        drain(codec)
    }

    private fun drain(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(info, 0)
            when {
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    applyOutputFormat(codec.outputFormat)
                }
                outputIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outputIndex)
                    if (outBuf != null && info.size > 0) {
                        val pcm = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        outBuf.get(pcm)
                        val mono = toMonoPcm16(pcm, outChannels, outEncoding)
                        if (mono.isNotEmpty()) onPcmMono(mono)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> {
                    // buffers changed — continue
                }
            }
        }
    }

    private fun applyOutputFormat(fmt: MediaFormat) {
        outChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        outEncoding = if (android.os.Build.VERSION.SDK_INT >= 24) {
            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        if (!formatLogged) {
            formatLogged = true
            PluginLog.b("ScrcpyUplink") {
                "Opus output format ch=$outChannels enc=$outEncoding " +
                    "sr=${fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)}"
            }
        }
    }

    fun stop() {
        val codec = decoder ?: return
        decoder = null
        runCatching {
            codec.stop()
            codec.release()
        }
        PluginLog.b("ScrcpyUplink") { "Opus decoder stopped" }
    }
}

/**
 * Normalize MediaCodec Opus PCM to mono PCM16 LE.
 */
fun toMonoPcm16(raw: ByteArray, channels: Int, encoding: Int): ByteArray {
    val ch = channels.coerceAtLeast(1)
    return when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> floatToMonoPcm16(raw, ch)
        AudioFormat.ENCODING_PCM_8BIT -> ByteArray(0) // unsupported
        else -> pcm16ToMono(raw, ch) // 16-bit default
    }
}

private fun floatToMonoPcm16(raw: ByteArray, channels: Int): ByteArray {
    val floats = raw.size / 4
    val frames = floats / channels
    if (frames <= 0) return ByteArray(0)
    val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    val mono = ByteArray(frames * 2)
    var di = 0
    repeat(frames) { f ->
        var sum = 0f
        repeat(channels) { c ->
            sum += bb.get(f * channels + c)
        }
        val s = (sum / channels).coerceIn(-1f, 1f)
        val v = if (s < 0) (s * 32768f).toInt() else (s * 32767f).toInt()
        mono[di++] = (v and 0xFF).toByte()
        mono[di++] = ((v shr 8) and 0xFF).toByte()
    }
    return mono
}

private fun pcm16ToMono(raw: ByteArray, channels: Int): ByteArray {
    if (channels == 1) {
        // Already mono — ensure even length.
        val n = raw.size - (raw.size % 2)
        return if (n == raw.size) raw else raw.copyOf(n)
    }
    val frames = raw.size / (channels * 2)
    if (frames <= 0) return ByteArray(0)
    val mono = ByteArray(frames * 2)
    var si = 0
    var di = 0
    repeat(frames) {
        var acc = 0
        repeat(channels) {
            val lo = raw[si].toInt() and 0xFF
            val hi = raw[si + 1].toInt() and 0xFF
            val sample = (lo or (hi shl 8)).toShort().toInt()
            acc += sample
            si += 2
        }
        val m = (acc / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        mono[di++] = (m and 0xFF).toByte()
        mono[di++] = ((m shr 8) and 0xFF).toByte()
    }
    return mono
}

/** @deprecated use [toMonoPcm16]; kept for any external callers. */
fun downmixStereoToMono(stereo: ByteArray): ByteArray = pcm16ToMono(stereo, 2)

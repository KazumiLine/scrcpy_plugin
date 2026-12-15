package io.mo.scrcpy_plugin.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.core.model.VideoCodecId
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Emits a low-rate H.264 black stream while PC uplink is absent.
 *
 * Without this, fan-out clients connect and block forever waiting for the
 * 12-byte codec meta — hooked camera apps appear frozen.
 */
class BlackPlaceholderFeed(
    // Match common Chrome/WebRTC ImageReader sizes better than 640x480.
    private val width: Int = 1280,
    private val height: Int = 720,
    private val fps: Int = 5,
    private val onMeta: (ScrcpyVideoCodecMeta) -> Unit,
    private val onFrame: (ScrcpyVideoFrame.Media) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null

    val meta = ScrcpyVideoCodecMeta(VideoCodecId.H264, width, height)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = thread(name = "scrcpy-black-placeholder", isDaemon = true) {
            try {
                runEncoder()
            } catch (t: Throwable) {
                PluginLog.b("BlackFeed") { "ended: ${t.message}" }
            } finally {
                running.set(false)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.interrupt()
        worker = null
    }

    private fun runEncoder() {
        val colorCandidates = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        )
        var codec: MediaCodec? = null
        var color = colorCandidates[0]
        var lastError: Throwable? = null
        for (c in colorCandidates) {
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, c)
                    setInteger(MediaFormat.KEY_BIT_RATE, 200_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                mc.start()
                codec = mc
                color = c
                break
            } catch (t: Throwable) {
                lastError = t
                runCatching { codec?.release() }
                codec = null
            }
        }
        val enc = codec ?: throw lastError ?: IllegalStateException("no H.264 encoder")
        try {
            onMeta(meta)
            PluginLog.b("BlackFeed") { "started ${width}x${height}@$fps color=$color" }

            val yuv = when (color) {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> blackI420(width, height)
                else -> blackNv12(width, height)
            }
            var ptsUs = 0L
            val frameIntervalUs = 1_000_000L / fps
            var configSent = false
            val info = MediaCodec.BufferInfo()

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val inIdx = enc.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    val buf = enc.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        buf.put(yuv)
                        enc.queueInputBuffer(inIdx, 0, yuv.size, ptsUs, 0)
                        ptsUs += frameIntervalUs
                    }
                }

                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, 0)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd0 = enc.outputFormat.getByteBuffer("csd-0")
                        val csd1 = enc.outputFormat.getByteBuffer("csd-1")
                        val config = mergeCsd(csd0, csd1)
                        if (config != null && !configSent) {
                            configSent = true
                            onFrame(
                                ScrcpyVideoFrame.Media(
                                    isConfig = true,
                                    isKeyFrame = false,
                                    pts = 0L,
                                    payload = config
                                )
                            )
                        }
                        continue
                    }
                    if (outIdx < 0) break
                    val out = enc.getOutputBuffer(outIdx)
                    if (out != null && info.size > 0) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        val nal = ByteArray(info.size)
                        out.get(nal)
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val isCfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isCfg) {
                            if (!configSent) {
                                configSent = true
                                onFrame(
                                    ScrcpyVideoFrame.Media(
                                        isConfig = true,
                                        isKeyFrame = false,
                                        pts = info.presentationTimeUs,
                                        payload = annexB(nal)
                                    )
                                )
                            }
                        } else {
                            onFrame(
                                ScrcpyVideoFrame.Media(
                                    isConfig = false,
                                    isKeyFrame = isKey,
                                    pts = info.presentationTimeUs,
                                    payload = annexB(nal)
                                )
                            )
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
                sleepQuiet(frameIntervalUs / 1000L)
            }
        } finally {
            runCatching {
                enc.stop()
                enc.release()
            }
        }
    }

    private fun mergeCsd(csd0: ByteBuffer?, csd1: ByteBuffer?): ByteArray? {
        if (csd0 == null) return null
        val a = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
        val b = if (csd1 != null) {
            ByteArray(csd1.remaining()).also { csd1.duplicate().get(it) }
        } else {
            ByteArray(0)
        }
        return annexB(a) + annexB(b)
    }

    private fun annexB(nal: ByteArray): ByteArray {
        if (nal.size >= 4 &&
            nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 0.toByte() && nal[3] == 1.toByte()
        ) {
            return nal
        }
        if (nal.size >= 3 &&
            nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()
        ) {
            return nal
        }
        return byteArrayOf(0, 0, 0, 1) + nal
    }

    private fun blackNv12(w: Int, h: Int): ByteArray {
        val ySize = w * h
        val out = ByteArray(ySize + ySize / 2)
        java.util.Arrays.fill(out, ySize, out.size, 0x80.toByte())
        return out
    }

    private fun blackI420(w: Int, h: Int): ByteArray {
        val ySize = w * h
        val cSize = ySize / 4
        val out = ByteArray(ySize + cSize * 2)
        java.util.Arrays.fill(out, ySize, out.size, 0x80.toByte())
        return out
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms.coerceAtLeast(1L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

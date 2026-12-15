package io.mo.scrcpy_plugin.xposed.camera

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Decodes scrcpy H.264/H.265 NAL units with MediaCodec onto [outputSurface]
 * or delivers NV21 via [onNv21].
 *
 * @param monotonicPtsForSurface when true (MediaRecorder), stamp buffers with
 *   wall-clock timestamps via [MediaCodec.releaseOutputBuffer] (ns) so the
 *   encoder receives frames; scrcpy absolute PTS alone often yields 0 samples.
 */
class VideoFrameDecoder(
    private val reader: XposedVideoReader,
    private val outputSurface: Surface? = null,
    private val onNv21: ((ByteArray, Int, Int) -> Unit)? = null,
    /** When false, decode loop exits (e.g. app no longer foreground). */
    private val shouldContinue: (() -> Boolean)? = null,
    private val monotonicPtsForSurface: Boolean = false,
    /** When false, [stop] does not close the shared [XposedVideoReader] (hub-owned). */
    private val closeReaderOnStop: Boolean = true,
    /** Called when decoder output dimensions are known (for GL compositor viewport). */
    private val onOutputSizeChanged: ((Int, Int) -> Unit)? = null
) {
    private val running = AtomicBoolean(false)
    @Volatile private var decodeThread: Thread? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var latestNv21: ByteArray? = null
    @Volatile private var nv21Width = 0
    @Volatile private var nv21Height = 0

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var vps: ByteArray? = null
    private var sawKeyFrame = false
    private var ppsWaitFrames = 0
    private var ptsBaseNs = -1L
    private var renderedFrames = 0

    fun latestNv21Copy(): ByteArray? = latestNv21?.clone()
    fun nv21Size(): Pair<Int, Int> = nv21Width to nv21Height

    fun start() {
        if (!running.compareAndSet(false, true)) return
        decodeThread = thread(name = "scrcpy-vdec", isDaemon = true) {
            try {
                runLoop()
            } catch (t: Throwable) {
                Log.w(TAG, "decode loop ended: ${t.message}")
            } finally {
                releaseCodec()
                running.set(false)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        decodeThread?.interrupt()
        decodeThread = null
        releaseCodec()
        if (closeReaderOnStop) {
            reader.close()
        }
    }

    private fun runLoop() {
        var meta = reader.meta
        var configured = false

        var foregroundChecks = 0
        var openLogStreak = 0
        while (running.get() && !Thread.currentThread().isInterrupted) {
            // Prefer foreground app only: background hooks must release goldfish codec.
            if (++foregroundChecks % 30 == 0 && shouldContinue?.invoke() == false) {
                Log.i(TAG, "decode loop stop: not foreground / inactive")
                break
            }
            if (!reader.ensureOpen()) {
                openLogStreak++
                if (openLogStreak == 1 || openLogStreak % 50 == 0) {
                    Log.i(TAG, "waiting for video fanout (streak=$openLogStreak)")
                }
                sleepQuiet(200)
                continue
            }
            openLogStreak = 0
            meta = reader.meta ?: meta

            val frame = reader.readFrame()
            if (frame == null) {
                sleepQuiet(50)
                continue
            }

            if (frame.isConfig) {
                val oldSps = sps
                val oldPps = pps
                val oldVps = vps
                rememberParamSets(frame.payload)
                // Live uplink often re-sends identical SPS/PPS every IDR. Releasing
                // MediaCodec each time thrash-kills c2.goldfish.h264.decoder.
                val changed = !bytesEq(oldSps, sps) || !bytesEq(oldPps, pps) || !bytesEq(oldVps, vps)
                if (configured && changed) {
                    Log.i(TAG, "param sets changed, reconfigure")
                    releaseCodec()
                    configured = false
                    sawKeyFrame = false
                }
                continue
            }

            if (!configured) {
                val metaNow = reader.meta ?: meta
                if (metaNow == null) {
                    sleepQuiet(50)
                    continue
                }
                meta = metaNow
                if (sps == null || pps == null) {
                    // Try treat payload as in-band param sets if present.
                    rememberParamSets(frame.payload)
                }
                if (sps == null) {
                    Log.w(TAG, "waiting for SPS before configure")
                    continue
                }
                // Wait briefly for PPS when available; configure with SPS alone after.
                if (pps == null) {
                    ppsWaitFrames++
                    if (ppsWaitFrames < 15) {
                        Log.w(TAG, "waiting for PPS before configure ($ppsWaitFrames)")
                        continue
                    }
                    Log.w(TAG, "configuring without PPS after wait")
                }
                if (!configure(metaNow)) {
                    sleepQuiet(100)
                    continue
                }
                configured = true
                sawKeyFrame = false
                ppsWaitFrames = 0
            }

            val nalType = h264NalType(frame.payload)
            if (!sawKeyFrame) {
                if (!(frame.isKeyFrame || nalType == 5)) {
                    continue
                }
                sawKeyFrame = true
            }

            try {
                feed(frame)
                drain()
            } catch (t: Throwable) {
                Log.w(TAG, "feed/drain error: ${t.message}, reconfigure")
                releaseCodec()
                configured = false
                sawKeyFrame = false
            }
        }
    }

    private fun rememberParamSets(nalWithStartCode: ByteArray) {
        // Config packets often concatenate SPS+PPS (annex-B). Walk every NAL.
        for (nal in splitAnnexB(nalWithStartCode)) {
            when (h264NalType(nal)) {
                7 -> sps = stripStartCode(nal)
                8 -> pps = stripStartCode(nal)
                32 -> vps = stripStartCode(nal) // HEVC VPS
                33 -> sps = stripStartCode(nal) // HEVC SPS
                34 -> pps = stripStartCode(nal) // HEVC PPS
            }
        }
    }

    private fun configure(meta: io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta): Boolean {
        return try {
            releaseCodec()
            val format = MediaFormat.createVideoFormat(meta.codec.mimeType, meta.width, meta.height)
            val spsBuf = sps
            val ppsBuf = pps
            if (spsBuf != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(spsBuf)))
            }
            if (ppsBuf != null) {
                format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(ppsBuf)))
            }
            // Live uplink: prefer ASAP decode over scheduled PTS buffering.
            runCatching { format.setInteger("low-latency", 1) }
            val surface = if (onNv21 == null) outputSurface else null
            val mc = MediaCodec.createDecoderByType(meta.codec.mimeType)
            mc.configure(format, surface, null, 0)
            mc.start()
            codec = mc
            nv21Width = meta.width
            nv21Height = meta.height
            onOutputSizeChanged?.invoke(meta.width, meta.height)
            Log.i(
                TAG,
                "decoder configured ${meta.codec} ${meta.width}x${meta.height} " +
                    "surface=${surface != null} sps=${spsBuf?.size} pps=${ppsBuf?.size}"
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "configure error: ${t.message}")
            releaseCodec()
            false
        }
    }

    private fun feed(frame: ScrcpyVideoFrame.Media) {
        val mc = codec ?: return
        val idx = mc.dequeueInputBuffer(20_000)
        if (idx < 0) return
        val buf = mc.getInputBuffer(idx) ?: return
        buf.clear()
        buf.put(frame.payload)
        var flags = 0
        if (frame.isKeyFrame || h264NalType(frame.payload) == 5) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        mc.queueInputBuffer(idx, 0, frame.payload.size, presentationTimeUs(frame.pts), flags)
    }

    private fun presentationTimeUs(@Suppress("UNUSED_PARAMETER") framePtsNs: Long): Long {
        // Always stamp with arrival wall-clock so Surface doesn't hold frames for
        // stale/network-jittered scrcpy PTS (that alone can look like ~1s lag).
        val now = SystemClock.elapsedRealtimeNanos()
        if (ptsBaseNs < 0L) ptsBaseNs = now
        return ((now - ptsBaseNs) / 1_000L).coerceAtLeast(0L)
    }

    private fun drain() {
        val mc = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(info, 0)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = mc.outputFormat
                    nv21Width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    nv21Height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    onOutputSizeChanged?.invoke(nv21Width, nv21Height)
                    Log.i(TAG, "output format $nv21Width x $nv21Height")
                }
                outIdx >= 0 -> {
                    val isCodecConfig =
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (onNv21 != null && info.size > 0) {
                        val out = mc.getOutputBuffer(outIdx)
                        if (out != null) {
                            val yuv = ByteArray(info.size)
                            out.position(info.offset)
                            out.get(yuv)
                            val nv21 = tryI420ToNv21(yuv, nv21Width, nv21Height)
                            latestNv21 = nv21
                            onNv21.invoke(nv21, nv21Width, nv21Height)
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                    } else if (outputSurface != null && !isCodecConfig) {
                        // Surface output often has info.size == 0; still must render.
                        val now = SystemClock.elapsedRealtimeNanos()
                        if (ptsBaseNs < 0L) ptsBaseNs = now
                        mc.releaseOutputBuffer(outIdx, now)
                        renderedFrames++
                        if (renderedFrames == 1 || renderedFrames % 60 == 0) {
                            Log.i(
                                TAG,
                                "surface rendered frames=$renderedFrames monotonic=$monotonicPtsForSurface"
                            )
                        }
                    } else {
                        mc.releaseOutputBuffer(outIdx, false)
                    }
                }
                else -> return
            }
        }
    }

    private fun tryI420ToNv21(i420: ByteArray, width: Int, height: Int): ByteArray {
        val ySize = width * height
        val cSize = ySize / 4
        if (i420.size < ySize + cSize * 2) return i420
        val nv21 = ByteArray(ySize + cSize * 2)
        System.arraycopy(i420, 0, nv21, 0, ySize)
        val uOff = ySize
        val vOff = ySize + cSize
        var di = ySize
        for (i in 0 until cSize) {
            nv21[di++] = i420[vOff + i]
            nv21[di++] = i420[uOff + i]
        }
        return nv21
    }

    private fun releaseCodec() {
        runCatching {
            codec?.stop()
            codec?.release()
        }
        codec = null
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val TAG = "ScrcpyPlugin-VDec"

        /** scrcpy frame PTS is nanoseconds; MediaCodec wants microseconds. */
        fun ptsNsToUs(ptsNs: Long): Long = (ptsNs / 1_000L).coerceAtLeast(0L)

        fun bytesEq(a: ByteArray?, b: ByteArray?): Boolean = when {
            a === b -> true
            a == null || b == null -> false
            else -> a.contentEquals(b)
        }

        fun h264NalType(nal: ByteArray): Int {
            var i = 0
            if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) {
                i = 4
            } else if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) {
                i = 3
            }
            if (i >= nal.size) return -1
            return nal[i].toInt() and 0x1F
        }

        fun stripStartCode(nal: ByteArray): ByteArray {
            return when {
                nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
                    nal[2] == 0.toByte() && nal[3] == 1.toByte() -> nal.copyOfRange(4, nal.size)
                nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
                    nal[2] == 1.toByte() -> nal.copyOfRange(3, nal.size)
                else -> nal
            }
        }

        fun withStartCode(raw: ByteArray): ByteArray =
            byteArrayOf(0, 0, 0, 1) + raw

        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>(2)
            var i = 0
            var start = -1
            while (i < data.size) {
                val sc4 = i + 3 < data.size &&
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
                val sc3 = !sc4 && i + 2 < data.size &&
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 1.toByte()
                if (sc4 || sc3) {
                    if (start >= 0 && start < i) {
                        out.add(data.copyOfRange(start, i))
                    }
                    start = i
                    i += if (sc4) 4 else 3
                } else {
                    i++
                }
            }
            if (start >= 0 && start < data.size) {
                out.add(data.copyOfRange(start, data.size))
            } else if (out.isEmpty() && data.isNotEmpty()) {
                out.add(data)
            }
            return out
        }
    }
}

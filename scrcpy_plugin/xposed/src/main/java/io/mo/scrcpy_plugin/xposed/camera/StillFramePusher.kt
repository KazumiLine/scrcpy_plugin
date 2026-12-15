package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.graphics.ImageFormat
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot still frame into an app [android.media.ImageReader] via [ImageWriter].
 *
 * Used on shutter (Telegram JPEG, AOSP ZSL YUV) instead of continuous inject,
 * which crashes AOSP ImageDistributor and races Telegram maxImages=1 readers.
 *
 * For ZSL YUV, [timestampNs] must equal [android.hardware.camera2.CaptureResult.SENSOR_TIMESTAMP].
 */
object StillFramePusher {

    private const val TAG = "ScrcpyPlugin-Still"
    private val busy = AtomicBoolean(false)
    private val pumpRunning = AtomicBoolean(false)

    @Volatile private var cachedNv21: ByteArray? = null
    @Volatile private var cachedW = 0
    @Volatile private var cachedH = 0
    @Volatile private var pumpThread: Thread? = null
    @Volatile private var pumpWidth = 1280
    @Volatile private var pumpHeight = 720
    @Volatile private var hubCacheListener: SharedVideoFrameHub.Nv21Listener? = null

    /** Optional: release goldfish preview MediaCodec before still buffer decode. */
    @Volatile var beforeStillDecode: (() -> Unit)? = null
    @Volatile var afterStillDecode: (() -> Unit)? = null

    fun updateCache(nv21: ByteArray, width: Int, height: Int) {
        cachedNv21 = nv21.clone()
        cachedW = width
        cachedH = height
    }

    fun clearCache() {
        cachedNv21 = null
        cachedW = 0
        cachedH = 0
    }

    fun hasCache(): Boolean = cachedNv21 != null && cachedW > 0 && cachedH > 0

    data class CachedFrame(val nv21: ByteArray, val width: Int, val height: Int)

    fun copyCached(): CachedFrame? {
        val src = cachedNv21 ?: return null
        val w = cachedW
        val h = cachedH
        if (w <= 0 || h <= 0) return null
        return CachedFrame(src.clone(), w, h)
    }

    /** Poll until a live/warmed NV21 frame is available, or timeout. */
    fun waitCached(timeoutMs: Long = 3000L): CachedFrame? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            copyCached()?.let { return it }
            sleepQuiet(50)
        }
        return copyCached()
    }

    /**
     * Keep NV21 cache refreshed from live uplink so stills match the preview stream.
     * Runs a dedicated buffer MediaCodec (separate fan-out TCP client).
     *
     * [width]/[height] are hints only (logging); cached frames keep the stream's
     * native aspect ratio and are never stretched to Camera previewSize.
     */
    fun startCachePump(ctx: Context, width: Int = 1280, height: Int = 720, tag: String = TAG) {
        pumpWidth = width.coerceAtLeast(16)
        pumpHeight = height.coerceAtLeast(16)
        if (SharedVideoFrameHub.isRunning()) {
            if (hubCacheListener == null) {
                hubCacheListener = SharedVideoFrameHub.addNv21Listener("still-cache") { data, w, h ->
                    updateCache(data, w, h)
                }
            }
            Log.i(tag, "cache pump attached to hub (hint ${pumpWidth}x${pumpHeight})")
            return
        }
        if (!pumpRunning.compareAndSet(false, true)) return
        pumpThread = kotlin.concurrent.thread(name = "scrcpy-cache-pump", isDaemon = true) {
            try {
                runCachePump(ctx, tag)
            } catch (t: Throwable) {
                Log.w(tag, "cache pump ended: ${t.message}")
            } finally {
                pumpRunning.set(false)
            }
        }
        Log.i(tag, "cache pump started (hint ${pumpWidth}x${pumpHeight})")
    }

    fun stopCachePump() {
        hubCacheListener?.let { SharedVideoFrameHub.removeNv21Listener(it) }
        hubCacheListener = null
        if (!pumpRunning.getAndSet(false)) return
        pumpThread?.interrupt()
        pumpThread = null
    }

    private fun runCachePump(ctx: Context, tag: String) {
        val reader = SharedVideoFrameHub.getReader(ctx)
        var opened = false
        repeat(50) {
            if (!pumpRunning.get()) return
            if (reader.ensureOpen()) {
                opened = true
                return@repeat
            }
            sleepQuiet(100)
        }
        if (!opened) {
            Log.w(tag, "cache pump: video reader unavailable")
            return
        }
        val meta = reader.meta ?: return
        var width = meta.width
        var height = meta.height
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var codec: MediaCodec? = null
        var sawKey = false
        val info = MediaCodec.BufferInfo()
        var lastUpdateMs = 0L

        fun ensureCodec(): Boolean {
            val s = sps ?: return false
            val p = pps ?: return false
            runCatching { codec?.stop(); codec?.release() }
            val format = MediaFormat.createVideoFormat(meta.codec.mimeType, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + s))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + p))
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            val mc = MediaCodec.createDecoderByType(meta.codec.mimeType)
            mc.configure(format, null, null, 0)
            mc.start()
            codec = mc
            return true
        }

        try {
            while (pumpRunning.get() && !Thread.currentThread().isInterrupted) {
                val frame = reader.readFrame()
                if (frame == null) {
                    sleepQuiet(20)
                    continue
                }
                if (frame.isConfig) {
                    when (h264NalType(frame.payload)) {
                        7, 33 -> sps = stripStartCode(frame.payload)
                        8, 34 -> pps = stripStartCode(frame.payload)
                    }
                    continue
                }
                if (codec == null) {
                    when (h264NalType(frame.payload)) {
                        7, 33 -> sps = stripStartCode(frame.payload)
                        8, 34 -> pps = stripStartCode(frame.payload)
                    }
                    if (!ensureCodec()) continue
                    sawKey = false
                }
                if (!sawKey && !(frame.isKeyFrame || h264NalType(frame.payload) == 5)) continue
                sawKey = true
                val mc = codec ?: continue
                try {
                    val inIdx = mc.dequeueInputBuffer(20_000)
                    if (inIdx >= 0) {
                        val buf = mc.getInputBuffer(inIdx) ?: continue
                        buf.clear()
                        buf.put(frame.payload)
                        var flags = 0
                        if (frame.isKeyFrame || h264NalType(frame.payload) == 5) {
                            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        }
                        mc.queueInputBuffer(inIdx, 0, frame.payload.size, frame.pts / 1_000L, flags)
                    }
                    while (true) {
                        val outIdx = mc.dequeueOutputBuffer(info, 0)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val fmt = mc.outputFormat
                                width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                                height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                            outIdx >= 0 -> {
                                if (info.size > 0) {
                                    val now = SystemClock.uptimeMillis()
                                    // ~5 fps cache refresh is enough for stills.
                                    if (now - lastUpdateMs >= 200L) {
                                        val img = mc.getOutputImage(outIdx)
                                        if (img != null) {
                                            // Keep uplink native aspect (e.g. 9:16). Do NOT
                                            // stretch into Camera previewSize (often 16:9).
                                            val nw = img.width.coerceAtLeast(2)
                                            val nh = img.height.coerceAtLeast(2)
                                            val nv21 = ImageReaderInjector.imageToNv21(
                                                img, nw, nh
                                            )
                                            img.close()
                                            if (nv21 != null) {
                                                updateCache(nv21, nw, nh)
                                                lastUpdateMs = now
                                            }
                                        }
                                    }
                                }
                                mc.releaseOutputBuffer(outIdx, false)
                            }
                            else -> break
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "cache pump decode error: ${t.message}")
                    runCatching { codec?.stop(); codec?.release() }
                    codec = null
                    sawKey = false
                }
            }
        } finally {
            runCatching { codec?.stop(); codec?.release() }
        }
    }

    /**
     * Queue a still from NV21 cache only (no MediaCodec). Fast path for ZSL ring fill.
     * Returns false if cache is empty.
     */
    fun pushFromCache(
        surface: Surface,
        width: Int,
        height: Int,
        format: Int,
        timestampNs: Long,
        tag: String = TAG
    ): Boolean {
        if (!ImageReaderInjector.isSupportedFormat(format)) return false
        val outW = width.coerceAtLeast(16)
        val outH = height.coerceAtLeast(16)
        val nv21 = scaleCached(outW, outH) ?: return false
        var writer: ImageWriter? = null
        return try {
            writer = createWriter(surface, format)
            val ok = when (format) {
                ImageFormat.JPEG -> queueJpeg(writer, nv21, outW, outH, timestampNs, tag)
                else -> queueYuv(writer, nv21, outW, outH, timestampNs, tag)
            }
            ok
        } catch (t: Throwable) {
            Log.w(tag, "pushFromCache failed: ${t.message}")
            false
        } finally {
            runCatching { writer?.close() }
        }
    }

    /**
     * Decode one frame into NV21 cache without ImageWriter (warmup for ZSL / still).
     * Optionally pauses preview MediaCodec via [beforeStillDecode].
     */
    fun warmCache(
        ctx: Context,
        width: Int = 1280,
        height: Int = 720,
        tag: String = TAG
    ): Boolean {
        if (hasCache()) return true
        if (!busy.compareAndSet(false, true)) return hasCache()
        return try {
            // Do not pause/resume preview here — initial warm runs before preview decoder.
            val reader = SharedVideoFrameHub.getReader(ctx)
            // Decode at stream native size (ignore Camera previewSize stretch).
            val frame = decodeOneNv21Native(reader, tag, timeoutMs = 8000L) ?: return false
            updateCache(frame.nv21, frame.width, frame.height)
            Log.i(tag, "still cache warmed ${cachedW}x${cachedH} (hint was ${width}x${height})")
            true
        } catch (t: Throwable) {
            Log.w(tag, "warmCache failed: ${t.message}")
            false
        } finally {
            busy.set(false)
        }
    }

    /**
     * Decode one virtual frame (or use cache) and queue into [surface].
     * Blocks the calling thread up to a few seconds; call from a worker if needed.
     */
    fun pushOnce(
        ctx: Context,
        surface: Surface,
        width: Int,
        height: Int,
        format: Int,
        timestampNs: Long = SystemClock.elapsedRealtimeNanos(),
        tag: String = TAG
    ): Boolean {
        if (!ImageReaderInjector.isSupportedFormat(format)) {
            Log.w(tag, "unsupported still format=$format")
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            Log.w(tag, "still push busy, skip")
            return false
        }
        var writer: ImageWriter? = null
        return try {
            val outW = width.coerceAtLeast(16)
            val outH = height.coerceAtLeast(16)
            var nv21 = scaleCached(outW, outH)
            if (nv21 == null) {
                runCatching { beforeStillDecode?.invoke() }
                try {
                    val reader = SharedVideoFrameHub.getReader(ctx)
                    val native = decodeOneNv21Native(reader, tag) ?: return false
                    updateCache(native.nv21, native.width, native.height)
                    nv21 = scaleCached(outW, outH) ?: return false
                } finally {
                    runCatching { afterStillDecode?.invoke() }
                }
            }
            writer = createWriter(surface, format)
            val ok = when (format) {
                ImageFormat.JPEG -> queueJpeg(writer, nv21, outW, outH, timestampNs, tag)
                else -> queueYuv(writer, nv21, outW, outH, timestampNs, tag)
            }
            Log.i(tag, "still push fmt=$format ${outW}x${outH} ts=$timestampNs ok=$ok")
            ok
        } catch (t: Throwable) {
            Log.w(tag, "still push failed: ${t.message}")
            false
        } finally {
            runCatching { writer?.close() }
            busy.set(false)
        }
    }

    private fun scaleCached(outW: Int, outH: Int): ByteArray? {
        val src = cachedNv21 ?: return null
        val sw = cachedW
        val sh = cachedH
        if (sw <= 0 || sh <= 0) return null
        if (sw == outW && sh == outH) return src.clone()
        // Center-crop (aspect-fill) then nearest-neighbor — never stretch 9:16 → 16:9.
        return scaleNv21CenterCrop(src, sw, sh, outW, outH)
    }

    /** Scale NV21 with center-crop so output aspect matches without squashing. */
    private fun scaleNv21CenterCrop(
        src: ByteArray,
        sw: Int,
        sh: Int,
        outW: Int,
        outH: Int
    ): ByteArray {
        val srcAspect = sw.toFloat() / sh.toFloat()
        val dstAspect = outW.toFloat() / outH.toFloat()
        val cropW: Int
        val cropH: Int
        val cropX: Int
        val cropY: Int
        if (srcAspect > dstAspect) {
            // Source wider than dest → crop sides.
            cropH = sh
            cropW = (sh * dstAspect).toInt().coerceAtLeast(2) and 1.inv()
            cropX = ((sw - cropW) / 2) and 1.inv()
            cropY = 0
        } else {
            // Source taller than dest → crop top/bottom.
            cropW = sw
            cropH = (sw / dstAspect).toInt().coerceAtLeast(2) and 1.inv()
            cropX = 0
            cropY = ((sh - cropH) / 2) and 1.inv()
        }
        val ySize = outW * outH
        val dst = ByteArray(ySize + ySize / 2)
        for (y in 0 until outH) {
            val sy = cropY + (y * cropH) / outH
            for (x in 0 until outW) {
                val sx = cropX + (x * cropW) / outW
                dst[y * outW + x] = src[sy * sw + sx]
            }
        }
        val uvDst = ySize
        val uvSrc = sw * sh
        val uvW = outW / 2
        val uvH = outH / 2
        val cropUvX = cropX / 2
        val cropUvY = cropY / 2
        val cropUvW = cropW / 2
        val cropUvH = cropH / 2
        val srcUvW = sw / 2
        for (y in 0 until uvH) {
            val sy = cropUvY + (y * cropUvH) / uvH
            for (x in 0 until uvW) {
                val sx = cropUvX + (x * cropUvW) / uvW
                val si = uvSrc + (sy * srcUvW + sx) * 2
                val di = uvDst + (y * uvW + x) * 2
                if (si + 1 < src.size && di + 1 < dst.size) {
                    dst[di] = src[si]
                    dst[di + 1] = src[si + 1]
                }
            }
        }
        return dst
    }

    /** Decode one frame at uplink native resolution (no stretch to Camera sizes). */
    private fun decodeOneNv21Native(
        reader: XposedVideoReader,
        tag: String,
        timeoutMs: Long = 2500L
    ): CachedFrame? {
        var opened = false
        repeat(40) {
            if (reader.ensureOpen()) {
                opened = true
                return@repeat
            }
            sleepQuiet(50)
        }
        if (!opened) {
            Log.w(tag, "video reader unavailable for still")
            return null
        }
        val meta = reader.meta ?: return null
        var width = meta.width
        var height = meta.height
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var codec: MediaCodec? = null
        var sawKey = false
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.uptimeMillis() + timeoutMs

        fun ensureCodec(): Boolean {
            val s = sps ?: return false
            val p = pps ?: return false
            runCatching { codec?.stop(); codec?.release() }
            val format = MediaFormat.createVideoFormat(meta.codec.mimeType, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + s))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + p))
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            val mc = MediaCodec.createDecoderByType(meta.codec.mimeType)
            mc.configure(format, null, null, 0)
            mc.start()
            codec = mc
            return true
        }

        try {
            while (SystemClock.uptimeMillis() < deadline) {
                val frame = reader.readFrame()
                if (frame == null) {
                    sleepQuiet(20)
                    continue
                }
                if (frame.isConfig) {
                    when (h264NalType(frame.payload)) {
                        7, 33 -> sps = stripStartCode(frame.payload)
                        8, 34 -> pps = stripStartCode(frame.payload)
                    }
                    continue
                }
                if (codec == null) {
                    when (h264NalType(frame.payload)) {
                        7, 33 -> sps = stripStartCode(frame.payload)
                        8, 34 -> pps = stripStartCode(frame.payload)
                    }
                    if (!ensureCodec()) continue
                    sawKey = false
                }
                if (!sawKey && !(frame.isKeyFrame || h264NalType(frame.payload) == 5)) continue
                sawKey = true

                val mc = codec ?: continue
                val inIdx = mc.dequeueInputBuffer(20_000)
                if (inIdx >= 0) {
                    val buf = mc.getInputBuffer(inIdx) ?: continue
                    buf.clear()
                    buf.put(frame.payload)
                    var flags = 0
                    if (frame.isKeyFrame || h264NalType(frame.payload) == 5) {
                        flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    mc.queueInputBuffer(inIdx, 0, frame.payload.size, frame.pts / 1_000L, flags)
                }
                while (true) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = mc.outputFormat
                            width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        outIdx >= 0 -> {
                            if (info.size > 0) {
                                val img = mc.getOutputImage(outIdx)
                                if (img != null) {
                                    val nw = img.width.coerceAtLeast(2)
                                    val nh = img.height.coerceAtLeast(2)
                                    val nv21 = ImageReaderInjector.imageToNv21(img, nw, nh)
                                    img.close()
                                    mc.releaseOutputBuffer(outIdx, false)
                                    if (nv21 != null) {
                                        return CachedFrame(nv21, nw, nh)
                                    }
                                    return null
                                }
                            }
                            mc.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }
            }
            Log.w(tag, "still decode timed out")
            return null
        } finally {
            runCatching { codec?.stop(); codec?.release() }
        }
    }

    private fun decodeOneNv21(
        reader: XposedVideoReader,
        outW: Int,
        outH: Int,
        tag: String,
        timeoutMs: Long = 2500L
    ): ByteArray? {
        val native = decodeOneNv21Native(reader, tag, timeoutMs) ?: return null
        if (native.width == outW && native.height == outH) return native.nv21
        return scaleNv21CenterCrop(native.nv21, native.width, native.height, outW, outH)
    }

    private fun createWriter(surface: Surface, imageFormat: Int): ImageWriter {
        return if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                ImageWriter.newInstance(surface, /* maxImages */ 2, imageFormat)
            }.getOrElse {
                ImageWriter.newInstance(surface, 2)
            }
        } else {
            ImageWriter.newInstance(surface, 2)
        }
    }

    private fun queueJpeg(
        writer: ImageWriter,
        nv21: ByteArray,
        w: Int,
        h: Int,
        timestampNs: Long,
        tag: String
    ): Boolean {
        val jpeg = ImageReaderInjector.nv21ToJpeg(nv21, w, h) ?: return false
        val dst = try {
            writer.dequeueInputImage()
        } catch (t: Throwable) {
            Log.w(tag, "JPEG dequeue failed: ${t.message}")
            return false
        } ?: return false
        return try {
            val plane = dst.planes[0].buffer
            plane.clear()
            if (jpeg.size > plane.capacity()) {
                Log.w(tag, "JPEG ${jpeg.size}B > plane ${plane.capacity()}")
                dst.close()
                return false
            }
            plane.put(jpeg)
            plane.flip()
            dst.timestamp = timestampNs
            writer.queueInputImage(dst)
            true
        } catch (t: Throwable) {
            Log.w(tag, "JPEG queue failed: ${t.message}")
            runCatching { dst.close() }
            false
        }
    }

    private fun queueYuv(
        writer: ImageWriter,
        nv21: ByteArray,
        w: Int,
        h: Int,
        timestampNs: Long,
        tag: String
    ): Boolean {
        val dst = try {
            writer.dequeueInputImage()
        } catch (t: Throwable) {
            Log.w(tag, "YUV dequeue failed: ${t.message}")
            return false
        } ?: return false
        return try {
            nv21IntoImage(nv21, w, h, dst)
            dst.timestamp = timestampNs
            writer.queueInputImage(dst)
            true
        } catch (t: Throwable) {
            Log.w(tag, "YUV queue failed: ${t.message}")
            runCatching { dst.close() }
            false
        }
    }

    /** Write NV21 into a YUV_420_888 (or similar) Image. */
    private fun nv21IntoImage(nv21: ByteArray, w: Int, h: Int, dst: android.media.Image) {
        val planes = dst.planes
        if (planes.isEmpty()) return
        val ySize = w * h
        val yPlane = planes[0]
        val yBuf = yPlane.buffer.duplicate()
        val dstW = dst.width
        val dstH = dst.height
        for (y in 0 until dstH) {
            val sy = (y * h) / dstH
            for (x in 0 until dstW) {
                val sx = (x * w) / dstW
                val dIdx = y * yPlane.rowStride + x * yPlane.pixelStride
                if (dIdx < yBuf.limit()) {
                    yBuf.put(dIdx, nv21[sy * w + sx])
                }
            }
        }
        val uPlane = planes.getOrNull(1) ?: return
        val vPlane = planes.getOrNull(2) ?: return
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()
        val uvW = dstW / 2
        val uvH = dstH / 2
        val srcUvW = w / 2
        val srcUvH = h / 2
        for (y in 0 until uvH) {
            val sy = (y * srcUvH) / uvH
            for (x in 0 until uvW) {
                val sx = (x * srcUvW) / uvW
                val si = ySize + (sy * srcUvW + sx) * 2
                val v = if (si < nv21.size) nv21[si] else 0x80.toByte()
                val u = if (si + 1 < nv21.size) nv21[si + 1] else 0x80.toByte()
                val uIdx = y * uPlane.rowStride + x * uPlane.pixelStride
                val vIdx = y * vPlane.rowStride + x * vPlane.pixelStride
                if (uIdx < uBuf.limit()) uBuf.put(uIdx, u)
                if (vIdx < vBuf.limit()) vBuf.put(vIdx, v)
            }
        }
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun h264NalType(nal: ByteArray): Int {
        var i = 0
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 0.toByte() && nal[3] == 1.toByte()
        ) i = 4
        else if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 1.toByte()
        ) i = 3
        if (i >= nal.size) return -1
        return nal[i].toInt() and 0x1F
    }

    private fun stripStartCode(nal: ByteArray): ByteArray = when {
        nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 0.toByte() && nal[3] == 1.toByte() -> nal.copyOfRange(4, nal.size)
        nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
            nal[2] == 1.toByte() -> nal.copyOfRange(3, nal.size)
        else -> nal
    }
}

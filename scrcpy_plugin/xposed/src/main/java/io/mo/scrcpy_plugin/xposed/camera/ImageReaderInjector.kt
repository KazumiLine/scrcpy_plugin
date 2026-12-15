package io.mo.scrcpy_plugin.xposed.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Feeds decoded frames into an app [android.media.ImageReader] via [ImageWriter].
 *
 * Chrome / WebRTC Camera2 path uses only ImageReader (no preview SurfaceTexture).
 * System Camera apps use preview Surface + still ImageReader (often JPEG);
 * both can be fed: preview stays on a separate Surface MediaCodec, while this
 * injector runs a buffer decoder and pushes into the ImageReader (fan-out allows
 * two TCP consumers in one process).
 *
 * MediaCodec cannot reliably drive ImageReader as a direct output Surface;
 * we decode to byte buffers and [ImageWriter.queueInputImage] instead.
 */
class ImageReaderInjector {
    private val started = AtomicBoolean(false)
    @Volatile private var writer: ImageWriter? = null
    @Volatile private var decodeThread: Thread? = null
    @Volatile private var videoReader: XposedVideoReader? = null
    @Volatile private var closeReaderOnStop: Boolean = true

    val isRunning: Boolean get() = started.get()

    fun start(
        ctx: android.content.Context,
        imageReaderSurface: Surface,
        targetWidth: Int = 0,
        targetHeight: Int = 0,
        imageFormat: Int = ImageFormat.YUV_420_888,
        tag: String = TAG
    ): Boolean {
        val reader = XposedVideoReader(ctx)
        return startFromHub(ctx, reader, imageReaderSurface, targetWidth, targetHeight, imageFormat, tag, closeReaderOnStop = true)
    }

    /** Uses a hub-owned [XposedVideoReader]; does not close it on [stop]. */
    fun startFromHub(
        ctx: android.content.Context,
        reader: XposedVideoReader,
        imageReaderSurface: Surface,
        targetWidth: Int = 0,
        targetHeight: Int = 0,
        imageFormat: Int = ImageFormat.YUV_420_888,
        tag: String = TAG,
        closeReaderOnStop: Boolean = false
    ): Boolean {
        if (!started.compareAndSet(false, true)) return true
        if (!isSupportedFormat(imageFormat)) {
            Log.w(tag, "ImageReader format $imageFormat not supported for inject")
            started.set(false)
            return false
        }
        return try {
            val w = createWriter(imageReaderSurface, imageFormat)
            writer = w
            videoReader = reader
            this.closeReaderOnStop = closeReaderOnStop
            decodeThread = thread(name = "scrcpy-img-inj", isDaemon = true) {
                try {
                    runDecodeLoop(reader, w, targetWidth, targetHeight, imageFormat, tag)
                } catch (t: Throwable) {
                    Log.w(tag, "ImageReader inject loop ended: ${t.message}")
                } finally {
                    started.set(false)
                    if (closeReaderOnStop) {
                        reader.close()
                    }
                }
            }
            Log.i(
                tag,
                "ImageReader injector started fmt=$imageFormat " +
                    "target=${targetWidth}x${targetHeight} hub=${!closeReaderOnStop}"
            )
            true
        } catch (t: Throwable) {
            Log.w(tag, "ImageReader injector start failed: ${t.message}")
            stop()
            false
        }
    }

    private fun createWriter(surface: Surface, imageFormat: Int): ImageWriter {
        return if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                ImageWriter.newInstance(surface, /* maxImages */ 3, imageFormat)
            }.getOrElse {
                ImageWriter.newInstance(surface, 3)
            }
        } else {
            ImageWriter.newInstance(surface, 3)
        }
    }

    private fun runDecodeLoop(
        reader: XposedVideoReader,
        writer: ImageWriter,
        targetWidth: Int,
        targetHeight: Int,
        imageFormat: Int,
        tag: String
    ) {
        var opened = false
        repeat(50) {
            if (!started.get()) return
            if (reader.ensureOpen()) {
                opened = true
                return@repeat
            }
            sleepQuiet(100)
        }
        if (!opened) {
            Log.w(tag, "video reader unavailable for ImageReader inject")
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
        var lastJpegPushMs = 0L

        fun ensureCodec(): Boolean {
            val s = sps ?: return false
            val p = pps ?: return false
            runCatching { codec?.stop(); codec?.release() }
            val format = MediaFormat.createVideoFormat(meta.codec.mimeType, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(s)))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(p)))
            // Byte-buffer output so we can copy into ImageWriter images.
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            val mc = MediaCodec.createDecoderByType(meta.codec.mimeType)
            mc.configure(format, /* surface */ null, null, 0)
            mc.start()
            codec = mc
            Log.i(tag, "buffer decoder configured ${width}x${height}")
            return true
        }

        while (started.get() && !Thread.currentThread().isInterrupted) {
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
                if (sps == null || pps == null) {
                    when (h264NalType(frame.payload)) {
                        7, 33 -> sps = stripStartCode(frame.payload)
                        8, 34 -> pps = stripStartCode(frame.payload)
                    }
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
                                val img = mc.getOutputImage(outIdx)
                                if (img != null) {
                                    // Still JPEG readers usually have maxImages=2; avoid
                                    // flooding the queue so the camera app can acquire on shutter.
                                    val now = System.currentTimeMillis()
                                    val minInterval =
                                        if (imageFormat == ImageFormat.JPEG) 100L else 0L
                                    if (now - lastJpegPushMs >= minInterval) {
                                        pushImage(
                                            writer, img, targetWidth, targetHeight,
                                            imageFormat, tag
                                        )
                                        lastJpegPushMs = now
                                    }
                                    img.close()
                                }
                            }
                            mc.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }
            } catch (t: Throwable) {
                Log.w(tag, "decode/push error: ${t.message}, reset codec")
                runCatching { codec?.stop(); codec?.release() }
                codec = null
                sawKey = false
            }
        }
        runCatching { codec?.stop(); codec?.release() }
    }

    private fun pushImage(
        writer: ImageWriter,
        src: Image,
        targetWidth: Int,
        targetHeight: Int,
        imageFormat: Int,
        tag: String
    ) {
        if (imageFormat == ImageFormat.JPEG) {
            pushJpeg(writer, src, targetWidth, targetHeight, tag)
            return
        }
        val dst = try {
            writer.dequeueInputImage()
        } catch (t: Throwable) {
            Log.w(tag, "dequeueInputImage failed: ${t.message}")
            return
        } ?: return
        try {
            val sameSize = src.width == dst.width && src.height == dst.height
            if (sameSize) {
                copyImage(src, dst)
            } else {
                // Chrome getUserMedia ImageReader size often differs from uplink
                // (e.g. 640x480 vs 1280x720). Scale instead of filling black.
                scaleImageNearest(src, dst)
            }
            dst.timestamp = System.nanoTime()
            writer.queueInputImage(dst)
        } catch (t: Throwable) {
            Log.w(tag, "queueInputImage failed: ${t.message}")
            runCatching { dst.close() }
        }
    }

    private fun pushJpeg(
        writer: ImageWriter,
        src: Image,
        targetWidth: Int,
        targetHeight: Int,
        tag: String
    ) {
        val outW = if (targetWidth > 0) targetWidth else src.width
        val outH = if (targetHeight > 0) targetHeight else src.height
        val nv21 = imageToNv21(src, outW, outH) ?: return
        val jpeg = nv21ToJpeg(nv21, outW, outH) ?: return
        val dst = try {
            writer.dequeueInputImage()
        } catch (t: Throwable) {
            Log.w(tag, "JPEG dequeueInputImage failed: ${t.message}")
            return
        } ?: return
        try {
            val plane = dst.planes[0].buffer
            plane.clear()
            if (jpeg.size > plane.capacity()) {
                Log.w(tag, "JPEG ${jpeg.size}B > plane ${plane.capacity()}")
                dst.close()
                return
            }
            plane.put(jpeg)
            plane.flip()
            dst.timestamp = System.nanoTime()
            writer.queueInputImage(dst)
        } catch (t: Throwable) {
            Log.w(tag, "JPEG queueInputImage failed: ${t.message}")
            runCatching { dst.close() }
        }
    }

    private fun fillBlack(dst: Image) {
        val planes = dst.planes
        if (planes.isEmpty()) return
        // Y plane → 0
        val y = planes[0].buffer.duplicate()
        y.clear()
        val yFill = ByteArray(y.remaining())
        y.put(yFill)
        // UV planes → 128
        for (i in 1 until planes.size) {
            val p = planes[i].buffer.duplicate()
            p.clear()
            val fill = ByteArray(p.remaining()) { 0x80.toByte() }
            p.put(fill)
        }
    }

    private fun copyImage(src: Image, dst: Image) {
        val srcPlanes = src.planes
        val dstPlanes = dst.planes
        val n = minOf(srcPlanes.size, dstPlanes.size)
        for (i in 0 until n) {
            val sp = srcPlanes[i].buffer.duplicate()
            val dp = dstPlanes[i].buffer.duplicate()
            val rowSrc = srcPlanes[i].rowStride
            val rowDst = dstPlanes[i].rowStride
            val pixSrc = srcPlanes[i].pixelStride
            val pixDst = dstPlanes[i].pixelStride
            val h = if (i == 0) src.height else (src.height + 1) / 2
            val w = if (i == 0) src.width else (src.width + 1) / 2
            // Always copy row-by-row; bulk copy breaks when rowStride includes padding.
            val rowBytes = w * pixSrc
            val tmp = ByteArray(rowBytes)
            for (row in 0 until h) {
                sp.position(row * rowSrc)
                sp.get(tmp, 0, minOf(rowBytes, sp.remaining()))
                if (pixSrc == pixDst && rowBytes <= rowDst) {
                    dp.position(row * rowDst)
                    dp.put(tmp, 0, minOf(rowBytes, dp.remaining()))
                } else {
                    for (col in 0 until w) {
                        val sIdx = col * pixSrc
                        val dIdx = row * rowDst + col * pixDst
                        if (sIdx < tmp.size && dIdx < dp.limit()) {
                            dp.put(dIdx, tmp[sIdx])
                        }
                    }
                }
            }
        }
    }

    /** Nearest-neighbor scale for YUV_420_888 (and similar flexible YUV). */
    private fun scaleImageNearest(src: Image, dst: Image) {
        val srcPlanes = src.planes
        val dstPlanes = dst.planes
        if (srcPlanes.isEmpty() || dstPlanes.isEmpty()) {
            fillBlack(dst)
            return
        }
        val n = minOf(srcPlanes.size, dstPlanes.size)
        for (i in 0 until n) {
            val sp = srcPlanes[i]
            val dp = dstPlanes[i]
            val srcBuf = sp.buffer.duplicate()
            val dstBuf = dp.buffer.duplicate()
            val srcW = if (i == 0) src.width else (src.width + 1) / 2
            val srcH = if (i == 0) src.height else (src.height + 1) / 2
            val dstW = if (i == 0) dst.width else (dst.width + 1) / 2
            val dstH = if (i == 0) dst.height else (dst.height + 1) / 2
            if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) continue
            for (y in 0 until dstH) {
                val sy = (y * srcH) / dstH
                for (x in 0 until dstW) {
                    val sx = (x * srcW) / dstW
                    val sIdx = sy * sp.rowStride + sx * sp.pixelStride
                    val dIdx = y * dp.rowStride + x * dp.pixelStride
                    if (sIdx < srcBuf.limit() && dIdx < dstBuf.limit()) {
                        dstBuf.put(dIdx, srcBuf.get(sIdx))
                    }
                }
            }
        }
    }

    fun stop() {
        started.set(false)
        val t = decodeThread
        decodeThread = null
        t?.interrupt()
        // Join so MediaCodec is released before a preview decoder starts.
        runCatching { t?.join(500) }
        if (closeReaderOnStop) {
            runCatching { videoReader?.close() }
        }
        videoReader = null
        runCatching { writer?.close() }
        writer = null
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "ScrcpyPlugin-ImgInj"

        fun isSupportedFormat(format: Int): Boolean = when (format) {
            ImageFormat.YUV_420_888,
            ImageFormat.NV21,
            ImageFormat.YV12,
            ImageFormat.JPEG -> true
            else -> false
        }

        fun nv21ToJpeg(nv21: ByteArray, width: Int, height: Int, quality: Int = 90): ByteArray? {
            return try {
                val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
                val baos = ByteArrayOutputStream()
                if (!yuv.compressToJpeg(Rect(0, 0, width, height), quality, baos)) return null
                baos.toByteArray()
            } catch (t: Throwable) {
                Log.w(TAG, "nv21ToJpeg failed: ${t.message}")
                null
            }
        }

        data class Nv21Frame(val data: ByteArray, val width: Int, val height: Int)

        /**
         * When Camera1 [setDisplayOrientation] is 90/270, preview is shown as portrait
         * (typically TextureView center-crops the landscape buffer). JPEG must use the
         * same crop — not the full 16:9 frame (looks flat) and not a 90° rotate.
         */
        fun matchCamera1Display(
            nv21: ByteArray,
            width: Int,
            height: Int,
            displayOrientation: Int
        ): Nv21Frame {
            val orient = ((displayOrientation % 360) + 360) % 360
            if (orient != 90 && orient != 270) {
                return Nv21Frame(nv21, width, height)
            }
            if (width <= 0 || height <= 0 || height >= width) {
                // Already portrait (or invalid) — keep as-is.
                return Nv21Frame(nv21, width, height)
            }
            // Portrait aspect matching rotated preview: visual W/H = height/width.
            val dstAspect = height.toFloat() / width.toFloat()
            return centerCropNv21ToAspect(nv21, width, height, dstAspect)
        }

        /** Center-crop NV21 to [dstAspect] (width/height), output keeps that aspect. */
        fun centerCropNv21ToAspect(
            src: ByteArray,
            sw: Int,
            sh: Int,
            dstAspect: Float
        ): Nv21Frame {
            if (sw <= 0 || sh <= 0 || dstAspect <= 0f) {
                return Nv21Frame(src, sw, sh)
            }
            val srcAspect = sw.toFloat() / sh.toFloat()
            val cropW: Int
            val cropH: Int
            val cropX: Int
            val cropY: Int
            if (srcAspect > dstAspect) {
                cropH = sh
                cropW = (sh * dstAspect).toInt().coerceAtLeast(2) and 1.inv()
                cropX = ((sw - cropW) / 2) and 1.inv()
                cropY = 0
            } else {
                cropW = sw
                cropH = (sw / dstAspect).toInt().coerceAtLeast(2) and 1.inv()
                cropX = 0
                cropY = ((sh - cropH) / 2) and 1.inv()
            }
            // Output size = crop size (portrait when dstAspect < 1).
            val outW = cropW.coerceAtLeast(2)
            val outH = cropH.coerceAtLeast(2)
            val ySize = outW * outH
            val dst = ByteArray(ySize + ySize / 2)
            for (y in 0 until outH) {
                val sy = cropY + y
                System.arraycopy(src, sy * sw + cropX, dst, y * outW, outW)
            }
            val uvSrc = sw * sh
            val uvDst = ySize
            val srcUvW = sw / 2
            val cropUvX = cropX / 2
            val cropUvY = cropY / 2
            val uvW = outW / 2
            val uvH = outH / 2
            for (y in 0 until uvH) {
                val sy = cropUvY + y
                for (x in 0 until uvW) {
                    val sx = cropUvX + x
                    val si = uvSrc + (sy * srcUvW + sx) * 2
                    val di = uvDst + (y * uvW + x) * 2
                    if (si + 1 < src.size && di + 1 < dst.size) {
                        dst[di] = src[si]
                        dst[di + 1] = src[si + 1]
                    }
                }
            }
            return Nv21Frame(dst, outW, outH)
        }

        /**
         * Rotate NV21 by 0/90/180/270 (clockwise), matching Camera1
         * [android.hardware.Camera.setDisplayOrientation].
         */
        fun rotateNv21(nv21: ByteArray, width: Int, height: Int, degrees: Int): Nv21Frame {
            val d = ((degrees % 360) + 360) % 360
            if (d == 0 || width <= 0 || height <= 0) {
                return Nv21Frame(nv21, width, height)
            }
            return when (d) {
                90 -> rotateNv21_90(nv21, width, height)
                180 -> rotateNv21_180(nv21, width, height)
                270 -> rotateNv21_270(nv21, width, height)
                else -> Nv21Frame(nv21, width, height)
            }
        }

        private fun rotateNv21_90(src: ByteArray, w: Int, h: Int): Nv21Frame {
            val outW = h
            val outH = w
            val ySize = outW * outH
            val dst = ByteArray(ySize + ySize / 2)
            // Y: (x,y) -> (h-1-y, x)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    dst[x * outW + (h - 1 - y)] = src[y * w + x]
                }
            }
            val uvSrc = w * h
            val uvDst = ySize
            val uvW = w / 2
            val uvH = h / 2
            for (y in 0 until uvH) {
                for (x in 0 until uvW) {
                    val si = uvSrc + (y * uvW + x) * 2
                    val dx = uvH - 1 - y
                    val dy = x
                    val di = uvDst + (dy * (outW / 2) + dx) * 2
                    dst[di] = src[si]
                    dst[di + 1] = src[si + 1]
                }
            }
            return Nv21Frame(dst, outW, outH)
        }

        private fun rotateNv21_180(src: ByteArray, w: Int, h: Int): Nv21Frame {
            val ySize = w * h
            val dst = ByteArray(ySize + ySize / 2)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    dst[(h - 1 - y) * w + (w - 1 - x)] = src[y * w + x]
                }
            }
            val uvSrc = ySize
            val uvW = w / 2
            val uvH = h / 2
            for (y in 0 until uvH) {
                for (x in 0 until uvW) {
                    val si = uvSrc + (y * uvW + x) * 2
                    val di = uvSrc + ((uvH - 1 - y) * uvW + (uvW - 1 - x)) * 2
                    dst[di] = src[si]
                    dst[di + 1] = src[si + 1]
                }
            }
            return Nv21Frame(dst, w, h)
        }

        private fun rotateNv21_270(src: ByteArray, w: Int, h: Int): Nv21Frame {
            val outW = h
            val outH = w
            val ySize = outW * outH
            val dst = ByteArray(ySize + ySize / 2)
            // Y: (x,y) -> (y, w-1-x)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    dst[(w - 1 - x) * outW + y] = src[y * w + x]
                }
            }
            val uvSrc = w * h
            val uvDst = ySize
            val uvW = w / 2
            val uvH = h / 2
            for (y in 0 until uvH) {
                for (x in 0 until uvW) {
                    val si = uvSrc + (y * uvW + x) * 2
                    val dx = y
                    val dy = uvW - 1 - x
                    val di = uvDst + (dy * (outW / 2) + dx) * 2
                    dst[di] = src[si]
                    dst[di + 1] = src[si + 1]
                }
            }
            return Nv21Frame(dst, outW, outH)
        }

        /** Scale [src] YUV planes into NV21 at [outW]x[outH]. */
        fun imageToNv21(src: Image, outW: Int, outH: Int): ByteArray? {
            if (outW <= 0 || outH <= 0) return null
            val planes = src.planes
            if (planes.isEmpty()) return null
            val ySize = outW * outH
            val nv21 = ByteArray(ySize + ySize / 2)
            val yPlane = planes[0]
            val yBuf = yPlane.buffer.duplicate()
            val srcW = src.width
            val srcH = src.height
            // Y
            for (y in 0 until outH) {
                val sy = (y * srcH) / outH
                for (x in 0 until outW) {
                    val sx = (x * srcW) / outW
                    val sIdx = sy * yPlane.rowStride + sx * yPlane.pixelStride
                    if (sIdx < yBuf.limit()) {
                        nv21[y * outW + x] = yBuf.get(sIdx)
                    }
                }
            }
            // UV → NV21 (VU interleaved). Prefer planes[2]=V, planes[1]=U when present.
            val uPlane = planes.getOrNull(1)
            val vPlane = planes.getOrNull(2)
            if (uPlane != null && vPlane != null) {
                val uBuf = uPlane.buffer.duplicate()
                val vBuf = vPlane.buffer.duplicate()
                val uvW = outW / 2
                val uvH = outH / 2
                val srcUvW = (srcW + 1) / 2
                val srcUvH = (srcH + 1) / 2
                var di = ySize
                for (y in 0 until uvH) {
                    val sy = (y * srcUvH) / uvH
                    for (x in 0 until uvW) {
                        val sx = (x * srcUvW) / uvW
                        val uIdx = sy * uPlane.rowStride + sx * uPlane.pixelStride
                        val vIdx = sy * vPlane.rowStride + sx * vPlane.pixelStride
                        nv21[di++] = if (vIdx < vBuf.limit()) vBuf.get(vIdx) else 0x80.toByte()
                        nv21[di++] = if (uIdx < uBuf.limit()) uBuf.get(uIdx) else 0x80.toByte()
                    }
                }
            } else {
                // Missing chroma — neutral gray UV.
                for (i in ySize until nv21.size) nv21[i] = 0x80.toByte()
            }
            return nv21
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

        private fun withStartCode(raw: ByteArray): ByteArray = byteArrayOf(0, 0, 0, 1) + raw
    }
}

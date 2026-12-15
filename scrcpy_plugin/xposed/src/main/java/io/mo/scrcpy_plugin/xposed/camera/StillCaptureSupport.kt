package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlin.concurrent.thread

/**
 * Shared still-capture helpers for Camera2 hooks.
 *
 * - Telegram: JPEG ImageReader filled when [capture] starts (one-shot, async)
 * - AOSP Camera2 ZSL: YUV ImageReader filled in [onCaptureCompleted] **before**
 *   the app callback, with timestamp == SENSOR_TIMESTAMP (sync; ImageDistributor)
 */
object StillCaptureSupport {

    data class ReaderInfo(val width: Int, val height: Int, val format: Int)

    @Volatile private var lastZslLogMs = 0L

    fun isLikelyStillRequest(request: CaptureRequest?): Boolean {
        if (request == null) return false
        val intent = request.get(CaptureRequest.CONTROL_CAPTURE_INTENT) ?: return false
        // Do NOT treat ZERO_SHUTTER_LAG as still — AOSP uses it for ZSL preview ring fill
        // via captureBurst, which must not trigger ImageWriter inject.
        return intent == CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE ||
            intent == CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT
    }

    fun firstRequest(arg0: Any?): CaptureRequest? = when (arg0) {
        is CaptureRequest -> arg0
        is List<*> -> arg0.firstOrNull() as? CaptureRequest
        else -> null
    }

    fun wrapCallback(
        original: CameraCaptureSession.CaptureCallback?,
        ctx: Context,
        previewActive: Boolean,
        readers: Map<Surface, ReaderInfo>,
        request: CaptureRequest?,
        fromBurst: Boolean,
        isRepeating: Boolean = false,
        tag: String
    ): CameraCaptureSession.CaptureCallback {
        val stillIntent = isLikelyStillRequest(request)
        val jpegReaders = readers.filter { it.value.format == ImageFormat.JPEG }
        // Telegram: single capture() + JPEG reader. Never on repeating / burst.
        val jpegNow = jpegReaders.isNotEmpty() && !fromBurst && !isRepeating
        // AOSP ZSL: keep shared YUV reader fed with CaptureResult.SENSOR_TIMESTAMP
        // on every completed capture (including ZSL preview ring fill). Freerunning
        // inject crashes ImageDistributor; timestamp-aligned inject does not.
        val zslYuvReaders = if (previewActive) {
            readers.filter {
                it.value.format == ImageFormat.YUV_420_888 ||
                    it.value.format == ImageFormat.NV21 ||
                    it.value.format == ImageFormat.YV12
            }
        } else {
            emptyMap()
        }
        if (zslYuvReaders.isEmpty() && !jpegNow && !stillIntent) {
            // Nothing to inject — return original callback unchanged when possible.
            if (original != null) return original
        }

        // Telegram / JPEG still: prefer live cache (no second decode / no preview pause).
        if (jpegNow) {
            val ts = SystemClock.elapsedRealtimeNanos()
            jpegReaders.forEach { (surf, info) ->
                thread(name = "scrcpy-still-jpeg", isDaemon = true) {
                    val ok = if (StillFramePusher.hasCache()) {
                        StillFramePusher.pushFromCache(
                            surface = surf,
                            width = info.width,
                            height = info.height,
                            format = ImageFormat.JPEG,
                            timestampNs = ts,
                            tag = tag
                        )
                    } else {
                        StillFramePusher.pushOnce(
                            ctx = ctx,
                            surface = surf,
                            width = info.width,
                            height = info.height,
                            format = ImageFormat.JPEG,
                            timestampNs = ts,
                            tag = tag
                        )
                    }
                    Log.i(tag, "JPEG still push ok=$ok ${info.width}x${info.height}")
                }
            }
            Log.i(tag, "JPEG still scheduled readers=${jpegReaders.size}")
        }

        return object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                timestamp: Long,
                frameNumber: Long
            ) {
                if (stillIntent && previewActive && readers.isNotEmpty()) {
                    thread(name = "scrcpy-still-shutter", isDaemon = true) {
                        readers.forEach { (surf, info) ->
                            val ok = if (StillFramePusher.hasCache()) {
                                StillFramePusher.pushFromCache(
                                    surface = surf,
                                    width = info.width,
                                    height = info.height,
                                    format = info.format,
                                    timestampNs = timestamp,
                                    tag = tag
                                )
                            } else {
                                StillFramePusher.pushOnce(
                                    ctx = ctx,
                                    surface = surf,
                                    width = info.width,
                                    height = info.height,
                                    format = info.format,
                                    timestampNs = timestamp,
                                    tag = tag
                                )
                            }
                            Log.i(tag, "still capture started push ok=$ok fmt=${info.format}")
                        }
                    }
                }
                original?.onCaptureStarted(session, request, timestamp, frameNumber)
            }

            override fun onCaptureProgressed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                partialResult: CaptureResult
            ) {
                original?.onCaptureProgressed(session, request, partialResult)
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                if (zslYuvReaders.isNotEmpty()) {
                    val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
                    if (sensorTs != null && sensorTs > 0L && StillFramePusher.hasCache()) {
                        zslYuvReaders.forEach { (surf, info) ->
                            val ok = StillFramePusher.pushFromCache(
                                surface = surf,
                                width = info.width,
                                height = info.height,
                                format = ImageFormat.YUV_420_888,
                                timestampNs = sensorTs,
                                tag = tag
                            )
                            if (ok) {
                                // Throttle: log ~1/sec
                                val now = SystemClock.uptimeMillis()
                                if (now - lastZslLogMs > 1000L) {
                                    lastZslLogMs = now
                                    Log.i(tag, "ZSL pushFromCache ok ts=$sensorTs ${info.width}x${info.height}")
                                }
                            }
                        }
                    }
                }
                original?.onCaptureCompleted(session, request, result)
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure
            ) {
                original?.onCaptureFailed(session, request, failure)
            }

            override fun onCaptureSequenceCompleted(
                session: CameraCaptureSession,
                sequenceId: Int,
                frameNumber: Long
            ) {
                original?.onCaptureSequenceCompleted(session, sequenceId, frameNumber)
            }

            override fun onCaptureSequenceAborted(
                session: CameraCaptureSession,
                sequenceId: Int
            ) {
                original?.onCaptureSequenceAborted(session, sequenceId)
            }

            override fun onCaptureBufferLost(
                session: CameraCaptureSession,
                request: CaptureRequest,
                target: Surface,
                frameNumber: Long
            ) {
                if (android.os.Build.VERSION.SDK_INT >= 24) {
                    original?.onCaptureBufferLost(session, request, target, frameNumber)
                }
            }
        }
    }

    fun findCallbackIndex(args: Array<*>): Int {
        for (i in args.indices) {
            if (args[i] is CameraCaptureSession.CaptureCallback) return i
        }
        return when {
            args.size >= 2 && (args[0] is CaptureRequest || args[0] is List<*>) -> 1
            else -> -1
        }
    }

    fun snapshotReaders(
        map: Map<Surface, ReaderInfo>
    ): Map<Surface, ReaderInfo> = HashMap(map)
}

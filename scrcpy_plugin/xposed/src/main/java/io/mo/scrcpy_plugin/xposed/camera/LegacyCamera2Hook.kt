package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.view.Surface
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.xposed.XBridge
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Legacy Xposed API 82 Camera2 hooks (same logic as [Camera2Hook]).
 *
 * Preview: MediaCodec → Surface. Still: one-shot StillFramePusher on capture().
 * Continuous ImageReader inject only when there is no preview (Lens / Chrome).
 */
object LegacyCamera2Hook {

    private const val TAG = "ScrcpyPlugin-LegacyCam2"

    private val installed = AtomicBoolean(false)
    private val virtual = VirtualSurfaceHolder()
    private val imageReaderSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    private val recordingSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    private val readerInfoBySurface: MutableMap<Surface, StillCaptureSupport.ReaderInfo> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var readerSurface: Surface? = null
    private val recordSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    @Volatile private var imageInjector: ImageReaderInjector? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var lastCloseEmitMs: Long = 0L
    @Volatile private var lastOpenEmitMs: Long = 0L
    @Volatile private var lastReaderWidth = 0
    @Volatile private var lastReaderHeight = 0
    @Volatile private var lastReaderFormat = ImageFormat.YUV_420_888
    private val cameraOpenCount = AtomicInteger(0)

    fun install(ctx: Context, pkg: String) {
        if (!installed.compareAndSet(false, true)) return
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg
        CameraInjectionSession.configure(appCtx!!, pkg)

        XposedHelpers.findAndHookMethod(
            ImageReader::class.java, "newInstance",
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val reader = param.result as? ImageReader ?: return
                    val w = param.args[0] as Int
                    val h = param.args[1] as Int
                    val fmt = param.args[2] as Int
                    lastReaderWidth = w
                    lastReaderHeight = h
                    lastReaderFormat = fmt
                    XposedBridge.log("$TAG: ImageReader ${w}x${h} fmt=$fmt")
                    runCatching {
                        val surf = reader.surface
                        if (surf != null) {
                            imageReaderSurfaces.add(surf)
                            readerInfoBySurface[surf] = StillCaptureSupport.ReaderInfo(w, h, fmt)
                        }
                    }
                }
            }
        )

        runCatching {
            XposedHelpers.findAndHookMethod(
                ImageReader::class.java, "getSurface",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val surf = param.result as? Surface ?: return
                        imageReaderSurfaces.add(surf)
                    }
                }
            )
        }

        XposedHelpers.findAndHookMethod(
            CaptureRequest.Builder::class.java, "addTarget", Surface::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val c = appCtx ?: return
                    if (!CameraInjectGate.shouldInject(c, callerPkg)) {
                        XposedBridge.log("$TAG: addTarget skip inject=false pkg=$callerPkg")
                        return
                    }
                    val real = param.args[0] as? Surface ?: return
                    if (real === virtual.surface) return
                    val isReader = imageReaderSurfaces.contains(real)
                    if (!isReader) {
                        if (previewSurface == null) {
                            previewSurface = real
                        } else if (real !== previewSurface) {
                            recordSurfaces.add(real)
                        }
                    } else {
                        readerSurface = real
                        readerInfoBySurface[real]?.let {
                            lastReaderWidth = it.width
                            lastReaderHeight = it.height
                            lastReaderFormat = it.format
                        }
                        XposedBridge.log("$TAG: addTarget ImageReader tracked")
                    }
                    param.args[0] = virtual.ensure()
                    XposedBridge.log("$TAG: addTarget → nullSurface reader=$isReader")
                }
            }
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "android.hardware.camera2.impl.CameraDeviceImpl",
                    null,
                    "createCaptureSession",
                    SessionConfiguration::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val c = appCtx ?: return
                            if (!CameraInjectGate.shouldInject(c, callerPkg)) {
                                XposedBridge.log(
                                    "$TAG: createCaptureSession(SessionConfiguration) skip inject=false"
                                )
                                return
                            }
                            // Do NOT virtual.reset() here: Chrome often addTarget() first, then
                            // createCaptureSession(). Resetting would swap the nullSurface and
                            // make CaptureRequest point at an unconfigured Surface → Starting hang.
                            val nullSurf = virtual.ensure()
                            val orig = param.args[0] as SessionConfiguration
                            val origSurfaces = orig.outputConfigurations.mapNotNull { it.surface }
                            bindSessionOutputs(origSurfaces)
                            param.args[0] = SessionConfiguration(
                                orig.sessionType,
                                listOf(OutputConfiguration(nullSurf)),
                                orig.executor,
                                orig.stateCallback
                            )
                            XposedBridge.log(
                                "$TAG: createCaptureSession(SessionConfiguration) → nullSurface"
                            )
                        }
                    }
                )
            }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                null,
                "createCaptureSession",
                List::class.java,
                CameraCaptureSession.StateCallback::class.java,
                Handler::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val c = appCtx ?: return
                        if (!CameraInjectGate.shouldInject(c, callerPkg)) {
                            XposedBridge.log("$TAG: createCaptureSession(List) skip inject=false")
                            return
                        }
                        @Suppress("UNCHECKED_CAST")
                        val outs = param.args[0] as? List<Surface>
                        bindSessionOutputs(outs)
                        // Keep the same nullSurface already used by addTarget (if any).
                        param.args[0] = listOf(virtual.ensure())
                        XposedBridge.log(
                            "$TAG: createCaptureSession(List) → nullSurface outs=${outs?.size}"
                        )
                    }
                }
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "android.hardware.camera2.impl.CameraDeviceImpl",
                    null,
                    "createCaptureSessionByOutputConfigurations",
                    List::class.java,
                    CameraCaptureSession.StateCallback::class.java,
                    Handler::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val c = appCtx ?: return
                            if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                            @Suppress("UNCHECKED_CAST")
                            val cfgs = param.args[0] as? List<*>
                            val surfaces = cfgs?.mapNotNull {
                                (it as? OutputConfiguration)?.surface
                            }.orEmpty()
                            bindSessionOutputs(surfaces)
                            param.args[0] = listOf(OutputConfiguration(virtual.ensure()))
                            XposedBridge.log(
                                "$TAG: createCaptureSessionByOutputConfigurations → nullSurface"
                            )
                        }
                    }
                )
            }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                null,
                "close",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        XposedBridge.log("$TAG: CameraDevice.close fired pkg=$callerPkg")
                        onCameraDeviceClosed("CameraDevice.close")
                    }
                }
            )
            XposedBridge.log("$TAG: hooked CameraDeviceImpl.close")
        }.onFailure {
            XposedBridge.log("$TAG: CameraDeviceImpl.close hook failed: ${it.message}")
        }

        // Many apps (incl. system Camera) tear down via session.close() without
        // immediately calling CameraDevice.close().
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraCaptureSessionImpl",
                null,
                "close",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (isCalledFromFinalize()) {
                            XposedBridge.log("$TAG: CaptureSession.close ignored (finalize)")
                            return
                        }
                        XposedBridge.log("$TAG: CaptureSession.close fired pkg=$callerPkg")
                        // Session teardown during ZSL reconfig is normal; only release
                        // the decoder when this process is no longer foreground.
                        val c = appCtx
                        if (c == null || !CameraInjectGate.isProcessForeground(c)) {
                            stopDecoder()
                        }
                    }
                }
            )
            XposedBridge.log("$TAG: hooked CameraCaptureSessionImpl.close")
        }.onFailure {
            XposedBridge.log("$TAG: CaptureSessionImpl.close hook failed: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.CameraManager",
                null,
                "openCamera",
                String::class.java,
                android.hardware.camera2.CameraDevice.StateCallback::class.java,
                Handler::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val id = param.args[0] as? String
                        virtual.reset()
                        onCameraOpened(id, "CameraManager.openCamera")
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                android.media.MediaRecorder::class.java, "getSurface",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val surf = param.result as? Surface ?: return
                        recordingSurfaces.add(surf)
                        XposedBridge.log("$TAG: MediaRecorder.getSurface tracked")
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                android.media.MediaRecorder::class.java, "setInputSurface", Surface::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val surf = param.args[0] as? Surface ?: return
                        recordingSurfaces.add(surf)
                        XposedBridge.log("$TAG: MediaRecorder.setInputSurface tracked")
                    }
                }
            )
        }

        XposedBridge.log("$TAG: installed in $pkg")
        hookCapture()
        StillFramePusher.beforeStillDecode = {
            CameraInjectionSession.stop()
        }
        StillFramePusher.afterStillDecode = {
            rebindSession()
        }
    }

    private fun hookCapture() {
        val sessionCls = "android.hardware.camera2.impl.CameraCaptureSessionImpl"
        listOf(
            "capture" to arrayOf(
                CaptureRequest::class.java,
                CameraCaptureSession.CaptureCallback::class.java,
                Handler::class.java
            ),
            "captureBurst" to arrayOf(
                List::class.java,
                CameraCaptureSession.CaptureCallback::class.java,
                Handler::class.java
            ),
            "setRepeatingRequest" to arrayOf(
                CaptureRequest::class.java,
                CameraCaptureSession.CaptureCallback::class.java,
                Handler::class.java
            ),
            "setRepeatingBurst" to arrayOf(
                List::class.java,
                CameraCaptureSession.CaptureCallback::class.java,
                Handler::class.java
            )
        ).forEach { (name, params) ->
            runCatching {
                XposedHelpers.findAndHookMethod(
                    sessionCls, null, name, *params,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val c = appCtx ?: return
                            if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                            if (readerInfoBySurface.isEmpty()) return
                            val cbIdx = StillCaptureSupport.findCallbackIndex(param.args)
                            if (cbIdx < 0) return
                            val orig = param.args[cbIdx] as? CameraCaptureSession.CaptureCallback
                            val readers = StillCaptureSupport.snapshotReaders(readerInfoBySurface)
                            val req = StillCaptureSupport.firstRequest(param.args.getOrNull(0))
                            val fromBurst = name == "captureBurst" || name == "setRepeatingBurst"
                            val isRepeating = name.startsWith("setRepeating")
                            param.args[cbIdx] = StillCaptureSupport.wrapCallback(
                                original = orig,
                                ctx = c,
                                previewActive = previewSurface != null,
                                readers = readers,
                                request = req,
                                fromBurst = fromBurst,
                                isRepeating = isRepeating,
                                tag = TAG
                            )
                        }
                    }
                )
            }.onFailure {
                XposedBridge.log("$TAG: hook $name failed: ${it.message}")
            }
        }
    }

    private fun onCameraOpened(cameraId: String?, detail: String) {
        val prev = cameraOpenCount.getAndIncrement()
        if (prev == 0) {
            emitCameraOpen(detail, cameraId = cameraId)
        } else {
            XposedBridge.log("$TAG: suppress camera.open (devices open=${cameraOpenCount.get()})")
        }
    }

    private fun onCameraDeviceClosed(detail: String) {
        stopDecoder()
        val remaining = cameraOpenCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            emitCameraClose(detail)
        } else {
            XposedBridge.log("$TAG: suppress camera.close (devices open=$remaining)")
        }
    }

    private fun isCalledFromFinalize(): Boolean =
        Thread.currentThread().stackTrace.any { it.methodName == "finalize" }

    private fun emitCameraOpen(detail: String, cameraId: String? = null) {
        val c = appCtx ?: return
        val now = System.currentTimeMillis()
        // openCamera + createCaptureSession often fire together.
        if (now - lastOpenEmitMs < 400L) return
        lastOpenEmitMs = now
        XBridge.emitDeviceEvent(
            c,
            type = DeviceEvent.TYPE_CAMERA,
            action = DeviceEvent.ACTION_OPEN,
            packageName = callerPkg,
            api = "Camera2",
            cameraId = cameraId,
            detail = detail
        )
    }

    private fun emitCameraClose(detail: String) {
        val c = appCtx ?: return
        // Debounce: session.close + device.close often fire together.
        val now = System.currentTimeMillis()
        if (now - lastCloseEmitMs < 400L) return
        lastCloseEmitMs = now
        XBridge.emitDeviceEvent(
            c,
            type = DeviceEvent.TYPE_CAMERA,
            action = DeviceEvent.ACTION_CLOSE,
            packageName = callerPkg,
            api = "Camera2",
            detail = detail
        )
    }

    private fun bindSessionOutputs(outs: List<Surface>?) {
        if (outs.isNullOrEmpty()) return
        val nonReaders = outs.filter { !imageReaderSurfaces.contains(it) }
        val readers = outs.filter { imageReaderSurfaces.contains(it) }
        nonReaders.firstOrNull()?.let { previewSurface = it }
        recordSurfaces.clear()
        nonReaders.drop(1).forEach { recordSurfaces.add(it) }
        readers.forEach { surf ->
            readerSurface = surf
            readerInfoBySurface[surf]?.let {
                lastReaderWidth = it.width
                lastReaderHeight = it.height
                lastReaderFormat = it.format
            }
        }
        rebindSession()
        if (nonReaders.isNotEmpty() && readers.isNotEmpty()) {
            val ctx = appCtx
            val info = readerInfoBySurface[readers.first()]
            val w = info?.width ?: lastReaderWidth.takeIf { it > 0 } ?: 1920
            val h = info?.height ?: lastReaderHeight.takeIf { it > 0 } ?: 1440
            if (ctx != null) {
                bindStillCacheIfNeeded(ctx, w, h)
            }
        }
    }

    private fun bindStillCacheIfNeeded(ctx: Context, width: Int, height: Int) {
        if (CameraInjectionSession.isRunning()) {
            XposedBridge.log("$TAG: still cache deferred (hub active)")
            return
        }
        if (!StillFramePusher.hasCache()) {
            XposedBridge.log("$TAG: warming still cache before session ${width}x${height}")
            StillFramePusher.warmCache(ctx, width, height, TAG)
        }
        StillFramePusher.startCachePump(ctx, width, height, TAG)
    }

    private fun rebindSession() {
        val ctx = appCtx ?: return
        if (!CameraInjectGate.isProcessForeground(ctx)) {
            XposedBridge.log("$TAG: skip session rebind: not foreground")
            return
        }
        val preview = previewSurface?.takeIf { it.isValid }
        val records = recordSurfaces.filter { it.isValid }.toList()
        val reader = readerSurface?.takeIf { it.isValid }
        val irOut = if (reader != null && preview == null) {
            val info = readerInfoBySurface[reader]
            InjectionOutputs.ImageReaderOutput(
                surface = reader,
                width = info?.width ?: lastReaderWidth,
                height = info?.height ?: lastReaderHeight,
                format = info?.format ?: lastReaderFormat
            )
        } else {
            null
        }
        val outputs = InjectionOutputs(
            previewSurface = preview,
            recordSurfaces = records,
            imageReader = irOut,
            needNv21 = false,
            tag = TAG
        )
        if (!outputs.hasSurfaceOutputs && !outputs.needsBufferDecode) return
        CameraInjectionSession.restart(outputs)
        XposedBridge.log(
            "$TAG: session rebound preview=${preview != null} record=${records.size} ir=${irOut != null}"
        )
    }

    private fun stopDecoder() {
        CameraInjectionSession.stop()
        previewSurface = null
        readerSurface = null
        recordSurfaces.clear()
        imageInjector = null
        StillFramePusher.stopCachePump()
        virtual.reset()
    }
}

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
import android.util.Log
import android.view.Surface
import io.github.libxposed.api.XposedInterface
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.xposed.XBridge
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Camera2 virtual camera injection (XVirtualCamera-style Surface redirect).
 * Decode/inject is unified via [CameraInjectionSession] + [SharedVideoFrameHub].
 */
object Camera2Hook {

    private const val TAG = "ScrcpyPlugin-Cam2"

    private val installed = AtomicBoolean(false)
    private val virtual = VirtualSurfaceHolder()
    private val imageReaderSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    private val readerInfoBySurface: MutableMap<Surface, StillCaptureSupport.ReaderInfo> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var readerSurface: Surface? = null
    private val recordSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())
    @Volatile private var readerWidth = 0
    @Volatile private var readerHeight = 0
    @Volatile private var readerFormat = ImageFormat.YUV_420_888
    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var lastCloseEmitMs: Long = 0L
    @Volatile private var lastOpenEmitMs: Long = 0L
    private val cameraOpenCount = AtomicInteger(0)

    fun install(api: XposedInterface, ctx: Context, pkg: String) {
        if (!installed.compareAndSet(false, true)) return
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg
        CameraInjectionSession.configure(appCtx!!, pkg)

        hookImageReader(api)
        hookAddTarget(api)
        hookCreateCaptureSession(api)
        hookCapture(api)
        StillFramePusher.beforeStillDecode = {
            CameraInjectionSession.stop()
        }
        StillFramePusher.afterStillDecode = {
            rebindSession(api)
        }

        api.log(Log.INFO, TAG, "installed in $pkg")
    }

    private fun hookImageReader(api: XposedInterface) {
        val m = findMethod(
            ImageReader::class.java, "newInstance",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!
        ) ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val w = chain.getArg(0) as Int
                val h = chain.getArg(1) as Int
                val fmt = chain.getArg(2) as Int
                readerWidth = w
                readerHeight = h
                readerFormat = fmt
                api.log(Log.INFO, TAG, "ImageReader.newInstance ${w}x${h} fmt=$fmt")
                val result = chain.proceed()
                (result as? ImageReader)?.surface?.let { surf ->
                    imageReaderSurfaces.add(surf)
                    readerInfoBySurface[surf] = StillCaptureSupport.ReaderInfo(w, h, fmt)
                }
                result
            }
    }

    private fun hookAddTarget(api: XposedInterface) {
        val m = findMethod(
            CaptureRequest.Builder::class.java, "addTarget", Surface::class.java
        ) ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val ctx = appCtx
                if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                    return@intercept chain.proceed()
                }
                val real = chain.getArg(0) as? Surface
                if (real != null && real !== virtual.surface) {
                    val isReader = imageReaderSurfaces.contains(real)
                    if (!isReader && previewSurface == null) {
                        previewSurface = real
                    } else if (!isReader && real !== previewSurface) {
                        recordSurfaces.add(real)
                    } else if (isReader) {
                        readerSurface = real
                        readerInfoBySurface[real]?.let {
                            readerWidth = it.width
                            readerHeight = it.height
                            readerFormat = it.format
                        }
                    }
                    return@intercept chain.proceed(arrayOf(virtual.ensure()))
                }
                chain.proceed()
            }
    }

    private fun hookCreateCaptureSession(api: XposedInterface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            findMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                "createCaptureSession",
                SessionConfiguration::class.java
            )?.let { m ->
                api.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val ctx = appCtx
                        if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                            return@intercept chain.proceed()
                        }
                        val nullSurf = virtual.ensure()
                        val orig = chain.getArg(0) as SessionConfiguration
                        collectSurfacesFromSession(orig.outputConfigurations.mapNotNull { it.surface })
                        rebindSession(api)
                        bindStillCacheIfNeeded(ctx)
                        val outCfg = OutputConfiguration(nullSurf)
                        val replacement = SessionConfiguration(
                            orig.sessionType,
                            listOf(outCfg),
                            orig.executor,
                            orig.stateCallback
                        )
                        api.log(Log.INFO, TAG, "createCaptureSession(SessionConfiguration) → nullSurface")
                        chain.proceed(arrayOf(replacement))
                    }
            }
        }

        findMethod(
            "android.hardware.camera2.impl.CameraDeviceImpl",
            "createCaptureSession",
            List::class.java,
            CameraCaptureSession.StateCallback::class.java,
            Handler::class.java
        )?.let { m ->
            api.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val ctx = appCtx
                    if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                        return@intercept chain.proceed()
                    }
                    @Suppress("UNCHECKED_CAST")
                    val outs = chain.getArg(0) as? List<*>
                    val surfaces = outs?.mapNotNull { it as? Surface }.orEmpty()
                    collectSurfacesFromSession(surfaces)
                    rebindSession(api)
                    bindStillCacheIfNeeded(ctx)
                    val args = chain.getArgs().toTypedArray()
                    args[0] = listOf(virtual.ensure())
                    api.log(Log.INFO, TAG, "createCaptureSession(List) → nullSurface outs=${surfaces.size}")
                    chain.proceed(args)
                }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            findMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                "createCaptureSessionByOutputConfigurations",
                List::class.java,
                CameraCaptureSession.StateCallback::class.java,
                Handler::class.java
            )?.let { m ->
                api.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val ctx = appCtx
                        if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                            return@intercept chain.proceed()
                        }
                        @Suppress("UNCHECKED_CAST")
                        val cfgs = chain.getArg(0) as? List<*>
                        val surfaces = cfgs?.mapNotNull {
                            (it as? OutputConfiguration)?.surface
                        }.orEmpty()
                        collectSurfacesFromSession(surfaces)
                        rebindSession(api)
                        bindStillCacheIfNeeded(ctx)
                        val args = chain.getArgs().toTypedArray()
                        args[0] = listOf(OutputConfiguration(virtual.ensure()))
                        api.log(Log.INFO, TAG, "createCaptureSessionByOutputConfigurations → nullSurface")
                        chain.proceed(args)
                    }
            }
        }

        findMethod("android.hardware.camera2.impl.CameraDeviceImpl", "close")?.let { m ->
            api.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    onCameraDeviceClosed("CameraDevice.close")
                    chain.proceed()
                }
        }

        findMethod("android.hardware.camera2.impl.CameraCaptureSessionImpl", "close")?.let { m ->
            api.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    if (!isCalledFromFinalize()) {
                        val c = appCtx
                        if (c == null || !CameraInjectGate.isProcessForeground(c)) {
                            stopDecoder()
                        }
                    }
                    chain.proceed()
                }
        }

        findMethod(
            android.hardware.camera2.CameraManager::class.java,
            "openCamera",
            String::class.java,
            android.hardware.camera2.CameraDevice.StateCallback::class.java,
            android.os.Handler::class.java
        )?.let { m ->
            api.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val id = chain.getArg(0) as? String
                    virtual.reset()
                    onCameraOpened(id, "CameraManager.openCamera")
                    chain.proceed()
                }
        }
    }

    private fun collectSurfacesFromSession(surfaces: List<Surface>) {
        val nonReaders = surfaces.filter { !imageReaderSurfaces.contains(it) }
        val readers = surfaces.filter { imageReaderSurfaces.contains(it) }
        nonReaders.firstOrNull()?.let { previewSurface = it }
        recordSurfaces.clear()
        nonReaders.drop(1).forEach { recordSurfaces.add(it) }
        readers.forEach { surf ->
            readerSurface = surf
            readerInfoBySurface[surf]?.let {
                readerWidth = it.width
                readerHeight = it.height
                readerFormat = it.format
            }
        }
    }

    private fun rebindSession(api: XposedInterface) {
        val ctx = appCtx ?: return
        if (!CameraInjectGate.isProcessForeground(ctx)) {
            api.log(Log.INFO, TAG, "skip session rebind: not foreground pkg=$callerPkg")
            return
        }
        val preview = previewSurface?.takeIf { it.isValid }
        val records = recordSurfaces.filter { it.isValid }.toList()
        val reader = readerSurface?.takeIf { it.isValid }
        val irOut = if (reader != null && preview == null) {
            val info = readerInfoBySurface[reader]
            InjectionOutputs.ImageReaderOutput(
                surface = reader,
                width = info?.width ?: readerWidth,
                height = info?.height ?: readerHeight,
                format = info?.format ?: readerFormat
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
        if (!outputs.hasSurfaceOutputs && !outputs.needsBufferDecode) {
            return
        }
        CameraInjectionSession.restart(outputs)
        api.log(
            Log.INFO, TAG,
            "session rebound preview=${preview != null} record=${records.size} ir=${irOut != null}"
        )
        val meta = SharedVideoFrameHub.getReader(ctx).meta
        if (meta != null) {
            CameraInjectGate.reportFrame(
                ctx, callerPkg, 1, meta.width, meta.height, meta.codec.name
            )
        }
    }

    private fun onCameraOpened(cameraId: String?, detail: String) {
        val prev = cameraOpenCount.getAndIncrement()
        if (prev == 0) {
            emitCameraOpen(detail, cameraId)
        }
    }

    private fun onCameraDeviceClosed(detail: String) {
        stopDecoder()
        val remaining = cameraOpenCount.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            emitCameraClose(detail)
        }
    }

    private fun isCalledFromFinalize(): Boolean =
        Thread.currentThread().stackTrace.any { it.methodName == "finalize" }

    private fun emitCameraOpen(detail: String, cameraId: String? = null) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (now - lastOpenEmitMs < 400L) return
        lastOpenEmitMs = now
        XBridge.emitDeviceEvent(
            ctx,
            type = DeviceEvent.TYPE_CAMERA,
            action = DeviceEvent.ACTION_OPEN,
            packageName = callerPkg,
            api = "Camera2",
            cameraId = cameraId,
            detail = detail
        )
    }

    private fun emitCameraClose(detail: String) {
        val ctx = appCtx ?: return
        val now = System.currentTimeMillis()
        if (now - lastCloseEmitMs < 400L) return
        lastCloseEmitMs = now
        XBridge.emitDeviceEvent(
            ctx,
            type = DeviceEvent.TYPE_CAMERA,
            action = DeviceEvent.ACTION_CLOSE,
            packageName = callerPkg,
            api = "Camera2",
            detail = detail
        )
    }

    private fun hookCapture(api: XposedInterface) {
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
            findMethod(sessionCls, name, *params)?.let { m ->
                api.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val ctx = appCtx
                        if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                            return@intercept chain.proceed()
                        }
                        if (readerInfoBySurface.isEmpty()) {
                            return@intercept chain.proceed()
                        }
                        val args = chain.getArgs().toTypedArray()
                        val cbIdx = StillCaptureSupport.findCallbackIndex(args)
                        if (cbIdx < 0) return@intercept chain.proceed()
                        val orig = args[cbIdx] as? CameraCaptureSession.CaptureCallback
                        val readers = StillCaptureSupport.snapshotReaders(readerInfoBySurface)
                        val req = StillCaptureSupport.firstRequest(args.getOrNull(0))
                        val fromBurst = name == "captureBurst" || name == "setRepeatingBurst"
                        val isRepeating = name.startsWith("setRepeating")
                        args[cbIdx] = StillCaptureSupport.wrapCallback(
                            original = orig,
                            ctx = ctx,
                            previewActive = previewSurface != null,
                            readers = readers,
                            request = req,
                            fromBurst = fromBurst,
                            isRepeating = isRepeating,
                            tag = TAG
                        )
                        chain.proceed(args)
                    }
            }
        }
    }

    private fun bindStillCacheIfNeeded(ctx: Context) {
        if (CameraInjectionSession.isRunning()) {
            Log.i(TAG, "still cache deferred (hub active)")
            return
        }
        val w = readerWidth.takeIf { it > 0 } ?: 1920
        val h = readerHeight.takeIf { it > 0 } ?: 1440
        if (!StillFramePusher.hasCache()) {
            Log.i(TAG, "warming still cache before session ${w}x$h")
            StillFramePusher.warmCache(ctx, w, h, TAG)
        }
        StillFramePusher.startCachePump(ctx, w, h, TAG)
    }

    fun stopDecoder() {
        CameraInjectionSession.stop()
        previewSurface = null
        readerSurface = null
        recordSurfaces.clear()
        StillFramePusher.stopCachePump()
        virtual.reset()
    }

    private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>?): Method? =
        runCatching { cls.getDeclaredMethod(name, *paramTypes) }
            .recoverCatching { cls.getMethod(name, *paramTypes) }
            .getOrNull()
            ?.also { it.isAccessible = true }

    private fun findMethod(className: String, name: String, vararg paramTypes: Class<*>?): Method? =
        runCatching {
            val cls = Class.forName(className)
            findMethod(cls, name, *paramTypes)
        }.getOrNull()
}

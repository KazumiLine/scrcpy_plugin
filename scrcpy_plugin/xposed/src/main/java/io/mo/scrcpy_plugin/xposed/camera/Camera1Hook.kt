package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import io.github.libxposed.api.XposedInterface
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.xposed.XBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera1 virtual camera injection (VCAM-style).
 * Decode/inject unified via [CameraInjectionSession] + [SharedVideoFrameHub].
 */
object Camera1Hook {

    private const val TAG = "ScrcpyPlugin-Cam1"

    private val installed = AtomicBoolean(false)
    private val virtual = VirtualSurfaceHolder()
    @Volatile private var dummyTexture: SurfaceTexture? = null

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var previewWidth = 640
    @Volatile private var previewHeight = 480
    @Volatile private var displayOrientation = 0
    @Volatile private var nv21CallbackActive = false

    fun install(api: XposedInterface, ctx: Context, pkg: String) {
        if (!installed.compareAndSet(false, true)) return
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg
        CameraInjectionSession.configure(appCtx!!, pkg)

        hookSetDisplayOrientation(api)
        hookSetPreviewTexture(api)
        hookSetPreviewDisplay(api)
        hookStartPreview(api)
        hookStopPreview(api)
        hookSetPreviewCallback(api)
        hookTakePicture(api)

        api.log(Log.INFO, TAG, "installed in $pkg")
        MediaRecorderCaptureInject.install(ctx, pkg)
    }

    private fun hookSetDisplayOrientation(api: XposedInterface) {
        val m = findMethod(
            Camera::class.java, "setDisplayOrientation", Int::class.javaPrimitiveType
        ) ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                displayOrientation = chain.getArg(0) as? Int ?: 0
                api.log(Log.INFO, TAG, "displayOrientation=$displayOrientation")
                chain.proceed()
            }
    }

    private fun hookSetPreviewTexture(api: XposedInterface) {
        val m = findMethod(Camera::class.java, "setPreviewTexture", SurfaceTexture::class.java) ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val ctx = appCtx
                if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                    return@intercept chain.proceed()
                }
                val realTex = chain.getArg(0) as? SurfaceTexture
                if (realTex != null) {
                    previewSurface = Surface(realTex)
                    val dummy = dummyTexture ?: SurfaceTexture(16).also { dummyTexture = it }
                    return@intercept chain.proceed(arrayOf(dummy))
                }
                chain.proceed()
            }
    }

    private fun hookSetPreviewDisplay(api: XposedInterface) {
        val m = findMethod(Camera::class.java, "setPreviewDisplay", SurfaceHolder::class.java) ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val ctx = appCtx
                if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                    return@intercept chain.proceed()
                }
                val holder = chain.getArg(0) as? SurfaceHolder
                val real = holder?.surface
                if (real != null && real.isValid) {
                    previewSurface = real
                }
                chain.proceed()
            }
    }

    private fun hookStartPreview(api: XposedInterface) {
        val m = findMethod(Camera::class.java, "startPreview") ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val ctx = appCtx
                if (ctx != null) {
                    XBridge.emitDeviceEvent(
                        ctx,
                        type = DeviceEvent.TYPE_CAMERA,
                        action = DeviceEvent.ACTION_OPEN,
                        packageName = callerPkg,
                        api = "Camera1",
                        detail = "startPreview"
                    )
                }
                if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                    return@intercept chain.proceed()
                }
                val cam = chain.getThisObject() as? Camera
                try {
                    val size = cam?.parameters?.previewSize
                    if (size != null) {
                        previewWidth = size.width
                        previewHeight = size.height
                    }
                } catch (_: Throwable) {
                }
                val result = chain.proceed()
                rebindSession(api)
                StillFramePusher.startCachePump(ctx, previewWidth, previewHeight, TAG)
                result
            }
    }

    private fun hookStopPreview(api: XposedInterface) {
        val m = findMethod(Camera::class.java, "stopPreview") ?: return
        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                stopDecoders()
                appCtx?.let { ctx ->
                    XBridge.emitDeviceEvent(
                        ctx,
                        type = DeviceEvent.TYPE_CAMERA,
                        action = DeviceEvent.ACTION_CLOSE,
                        packageName = callerPkg,
                        api = "Camera1",
                        detail = "stopPreview"
                    )
                }
                chain.proceed()
            }
    }

    private fun hookSetPreviewCallback(api: XposedInterface) {
        val variants = listOf(
            findMethod(Camera::class.java, "setPreviewCallback", Camera.PreviewCallback::class.java),
            findMethod(Camera::class.java, "setPreviewCallbackWithBuffer", Camera.PreviewCallback::class.java),
            findMethod(Camera::class.java, "setOneShotPreviewCallback", Camera.PreviewCallback::class.java)
        )
        for (m in variants) {
            m ?: continue
            api.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val ctx = appCtx
                    if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                        return@intercept chain.proceed()
                    }
                    val cb = chain.getArg(0) as? Camera.PreviewCallback
                    if (cb != null) {
                        nv21CallbackActive = true
                        rebindSession(api)
                        val wrapped = Camera.PreviewCallback { data, camera ->
                            val nv21 = CameraInjectionSession.latestNv21Copy()
                                ?: StillFramePusher.copyCached()?.nv21
                            if (nv21 != null && data != null && nv21.size <= data.size) {
                                System.arraycopy(nv21, 0, data, 0, nv21.size)
                            }
                            cb.onPreviewFrame(data, camera)
                        }
                        return@intercept chain.proceed(arrayOf(wrapped))
                    }
                    chain.proceed()
                }
        }
    }

    private fun hookTakePicture(api: XposedInterface) {
        val m = findMethod(
            Camera::class.java, "takePicture",
            Camera.ShutterCallback::class.java,
            Camera.PictureCallback::class.java,
            Camera.PictureCallback::class.java,
            Camera.PictureCallback::class.java
        ) ?: findMethod(
            Camera::class.java, "takePicture",
            Camera.ShutterCallback::class.java,
            Camera.PictureCallback::class.java,
            Camera.PictureCallback::class.java
        ) ?: return

        api.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val ctx = appCtx
                if (ctx == null || !CameraInjectGate.shouldInject(ctx, callerPkg)) {
                    return@intercept chain.proceed()
                }
                val camera = chain.getThisObject() as? Camera
                val args = chain.getArgs().toTypedArray()
                val shutter = args.getOrNull(0) as? Camera.ShutterCallback
                var jpegCb: Camera.PictureCallback? = null
                for (i in args.indices.reversed()) {
                    val cb = args[i] as? Camera.PictureCallback ?: continue
                    jpegCb = cb
                    break
                }
                val mainHandler = Handler(Looper.getMainLooper())
                Thread {
                    val frame = resolveStillNv21(ctx, api)
                    val jpeg = if (frame != null) {
                        val matched = ImageReaderInjector.matchCamera1Display(
                            frame.nv21, frame.width, frame.height, displayOrientation
                        )
                        CameraInjectGate.reportFrame(
                            ctx, callerPkg, matched.data.size,
                            matched.width, matched.height, "JPEG"
                        )
                        ImageReaderInjector.nv21ToJpeg(
                            matched.data, matched.width, matched.height
                        )?.also {
                            api.log(
                                Log.INFO, TAG,
                                "takePicture JPEG ${matched.width}x${matched.height} " +
                                    "(from ${frame.width}x${frame.height} " +
                                    "orient=$displayOrientation) bytes=${it.size}"
                            )
                        }
                    } else {
                        api.log(Log.WARN, TAG, "takePicture: no virtual frame (skip black placeholder)")
                        null
                    }
                    val out = jpeg
                    mainHandler.post {
                        try {
                            shutter?.onShutter()
                        } catch (_: Throwable) {
                        }
                        try {
                            jpegCb?.onPictureTaken(out, camera)
                        } catch (t: Throwable) {
                            api.log(Log.WARN, TAG, "onPictureTaken failed: ${t.message}")
                        }
                    }
                }.also { it.isDaemon = true; it.name = "scrcpy-cam1-jpeg"; it.start() }
                null
            }
    }

    private fun resolveStillNv21(
        ctx: Context,
        api: XposedInterface
    ): StillFramePusher.CachedFrame? {
        StillFramePusher.startCachePump(ctx, previewWidth, previewHeight, TAG)
        StillFramePusher.waitCached(2500L)?.let { return it }

        CameraInjectionSession.latestNv21Copy()?.let { nv21 ->
            val (w, h) = SharedVideoFrameHub.nv21Size()
            if (w > 0 && h > 0) {
                StillFramePusher.updateCache(nv21, w, h)
                return StillFramePusher.CachedFrame(nv21, w, h)
            }
        }

        CameraInjectionSession.stop()
        return try {
            if (StillFramePusher.warmCache(ctx, previewWidth, previewHeight, TAG)) {
                StillFramePusher.copyCached()
            } else {
                null
            }
        } finally {
            rebindSession(api)
        }
    }

    private fun rebindSession(api: XposedInterface) {
        val ctx = appCtx ?: return
        val surface = previewSurface?.takeIf { it.isValid } ?: return
        if (!CameraInjectGate.isProcessForeground(ctx)) {
            api.log(Log.INFO, TAG, "skip session rebind: not foreground")
            return
        }
        val outputs = InjectionOutputs(
            previewSurface = surface,
            recordSurfaces = MediaRecorderCaptureInject.activeRecordSurfaces(),
            needNv21 = nv21CallbackActive,
            tag = TAG
        )
        CameraInjectionSession.restart(outputs)
        api.log(Log.INFO, TAG, "session rebound preview nv21=$nv21CallbackActive")
    }

    private fun stopDecoders() {
        CameraInjectionSession.stop()
        nv21CallbackActive = false
        StillFramePusher.stopCachePump()
        virtual.reset()
        runCatching { dummyTexture?.release() }
        dummyTexture = null
        previewSurface = null
    }

    private fun findMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>?): Method? =
        runCatching { cls.getDeclaredMethod(name, *paramTypes) }
            .recoverCatching { cls.getMethod(name, *paramTypes) }
            .getOrNull()
            ?.also { it.isAccessible = true }
}

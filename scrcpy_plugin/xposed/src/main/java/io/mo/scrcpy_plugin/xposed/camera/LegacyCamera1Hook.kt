package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.xposed.XBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Legacy Xposed API 82 Camera1 hooks (same logic as [Camera1Hook]).
 */
@Suppress("DEPRECATION")
object LegacyCamera1Hook {

    private const val TAG = "ScrcpyPlugin-LegacyCam1"
    private val installed = AtomicBoolean(false)

    @Volatile private var dummyTexture: SurfaceTexture? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var previewWidth = 640
    @Volatile private var previewHeight = 480
    @Volatile private var displayOrientation = 0
    @Volatile private var nv21CallbackActive = false

    fun install(ctx: Context, pkg: String) {
        if (!installed.compareAndSet(false, true)) return
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg
        CameraInjectionSession.configure(appCtx!!, pkg)

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setDisplayOrientation", Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    displayOrientation = param.args[0] as? Int ?: 0
                    XposedBridge.log("$TAG: displayOrientation=$displayOrientation")
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setPreviewTexture", SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val c = appCtx ?: return
                    if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                    val realTex = param.args[0] as? SurfaceTexture ?: return
                    previewSurface = Surface(realTex)
                    val dummy = dummyTexture ?: SurfaceTexture(16).also { dummyTexture = it }
                    param.args[0] = dummy
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setPreviewDisplay", SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val c = appCtx ?: return
                    if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                    val holder = param.args[0] as? SurfaceHolder
                    val real = holder?.surface
                    if (real != null && real.isValid) previewSurface = real
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "startPreview",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val c = appCtx ?: return
                    XBridge.emitDeviceEvent(
                        c,
                        type = DeviceEvent.TYPE_CAMERA,
                        action = DeviceEvent.ACTION_OPEN,
                        packageName = callerPkg,
                        api = "Camera1",
                        detail = "startPreview"
                    )
                    if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                    try {
                        val size = (param.thisObject as Camera).parameters?.previewSize
                        if (size != null) {
                            previewWidth = size.width
                            previewHeight = size.height
                        }
                    } catch (_: Throwable) {
                    }
                    rebindSession()
                    StillFramePusher.startCachePump(c, previewWidth, previewHeight, TAG)
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "stopPreview",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    stopDecoders()
                    val c = appCtx ?: return
                    XBridge.emitDeviceEvent(
                        c,
                        type = DeviceEvent.TYPE_CAMERA,
                        action = DeviceEvent.ACTION_CLOSE,
                        packageName = callerPkg,
                        api = "Camera1",
                        detail = "stopPreview"
                    )
                }
            }
        )

        for (name in listOf(
            "setPreviewCallback",
            "setPreviewCallbackWithBuffer",
            "setOneShotPreviewCallback"
        )) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    Camera::class.java, name, Camera.PreviewCallback::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val c = appCtx ?: return
                            if (!CameraInjectGate.shouldInject(c, callerPkg)) return
                            val cb = param.args[0] as? Camera.PreviewCallback ?: return
                            nv21CallbackActive = true
                            rebindSession()
                            param.args[0] = Camera.PreviewCallback { data, camera ->
                                val nv21 = CameraInjectionSession.latestNv21Copy()
                                    ?: StillFramePusher.copyCached()?.nv21
                                if (nv21 != null && data != null && nv21.size <= data.size) {
                                    System.arraycopy(nv21, 0, data, 0, nv21.size)
                                }
                                cb.onPreviewFrame(data, camera)
                            }
                        }
                    }
                )
            }
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                Camera::class.java, "takePicture",
                Camera.ShutterCallback::class.java,
                Camera.PictureCallback::class.java,
                Camera.PictureCallback::class.java,
                Camera.PictureCallback::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        handleTakePicture(param)
                    }
                }
            )
        }.onFailure {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    Camera::class.java, "takePicture",
                    Camera.ShutterCallback::class.java,
                    Camera.PictureCallback::class.java,
                    Camera.PictureCallback::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            handleTakePicture(param)
                        }
                    }
                )
            }
        }

        XposedBridge.log("$TAG: installed in $pkg")
        MediaRecorderCaptureInject.install(ctx, pkg)
    }

    private fun handleTakePicture(param: XC_MethodHook.MethodHookParam) {
        val c = appCtx ?: return
        if (!CameraInjectGate.shouldInject(c, callerPkg)) return
        val camera = param.thisObject as? Camera
        val shutter = param.args.getOrNull(0) as? Camera.ShutterCallback
        var jpegCb: Camera.PictureCallback? = null
        for (i in param.args.indices.reversed()) {
            val cb = param.args[i] as? Camera.PictureCallback ?: continue
            jpegCb = cb
            break
        }
        param.result = null // skip hardware takePicture
        // Camera1 delivers shutter / JPEG on the calling (usually main) thread.
        // Telegram touches views in onPictureTaken — must not run on a worker.
        val mainHandler = Handler(Looper.getMainLooper())
        Thread {
            val frame = resolveStillNv21(c)
            // Uplink is often 16:9; Camera1 portrait preview center-crops it.
            // Match that crop — do not stretch, do not rotate 90°.
            val jpeg = if (frame != null) {
                val matched = ImageReaderInjector.matchCamera1Display(
                    frame.nv21, frame.width, frame.height, displayOrientation
                )
                CameraInjectGate.reportFrame(
                    c, callerPkg, matched.data.size, matched.width, matched.height, "JPEG"
                )
                ImageReaderInjector.nv21ToJpeg(matched.data, matched.width, matched.height)
                    ?.also {
                        XposedBridge.log(
                            "$TAG: takePicture JPEG ${matched.width}x${matched.height} " +
                                "(from ${frame.width}x${frame.height} orient=$displayOrientation) " +
                                "bytes=${it.size}"
                        )
                    }
            } else {
                XposedBridge.log("$TAG: takePicture: no virtual frame (skip black placeholder)")
                null
            }
            val out = jpeg
            mainHandler.post {
                try {
                    shutter?.onShutter()
                } catch (_: Throwable) {
                }
                try {
                    // null data: app may retry / show error — better than black frame.
                    jpegCb?.onPictureTaken(out, camera)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG: onPictureTaken failed: ${t.message}")
                }
            }
        }.also { it.isDaemon = true; it.name = "scrcpy-leg-cam1-jpeg"; it.start() }
    }

    /**
     * Prefer live cache pump (same stream as preview). Avoid starting a second
     * NV21 MediaCodec on goldfish — that races the surface decoder and yields
     * empty frames → black JPEG placeholder.
     */
    private fun resolveStillNv21(ctx: Context): StillFramePusher.CachedFrame? {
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
            rebindSession()
        }
    }

    private fun rebindSession() {
        val ctx = appCtx ?: return
        val surface = previewSurface?.takeIf { it.isValid } ?: return
        if (!CameraInjectGate.isProcessForeground(ctx)) return
        CameraInjectionSession.restart(
            InjectionOutputs(
                previewSurface = surface,
                recordSurfaces = MediaRecorderCaptureInject.activeRecordSurfaces(),
                needNv21 = nv21CallbackActive,
                tag = TAG
            )
        )
        XposedBridge.log("$TAG: session rebound preview nv21=$nv21CallbackActive")
    }

    private fun stopDecoders() {
        CameraInjectionSession.stop()
        nv21CallbackActive = false
        StillFramePusher.stopCachePump()
        runCatching { dummyTexture?.release() }
        dummyTexture = null
        previewSurface = null
    }
}

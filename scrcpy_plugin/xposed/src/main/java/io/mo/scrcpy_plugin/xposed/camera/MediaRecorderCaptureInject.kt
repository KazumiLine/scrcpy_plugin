package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.media.MediaRecorder
import android.util.Log
import android.view.Surface
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * Camera1 [MediaRecorder.setCamera] recording pulls frames from HAL (Stagefright
 * CameraSource), bypassing our preview SurfaceTexture swap → empty / wrong video.
 *
 * Rewrite VIDEO source CAMERA→SURFACE, skip setCamera, and feed
 * [MediaCodec.createPersistentInputSurface] from the virtual uplink.
 */
object MediaRecorderCaptureInject {

    private const val TAG = "ScrcpyPlugin-MR"

    private val patched = Collections.newSetFromMap(WeakHashMap<MediaRecorder, Boolean>())
    private val surfaces = WeakHashMap<MediaRecorder, Surface>()
    private val activeRecordSurfaces: MutableSet<Surface> =
        Collections.newSetFromMap(WeakHashMap())

    @Volatile private var appCtx: Context? = null
    @Volatile private var callerPkg: String = ""
    @Volatile private var installed = false

    fun activeRecordSurfaces(): List<Surface> =
        synchronized(activeRecordSurfaces) { activeRecordSurfaces.filter { it.isValid } }

    fun install(ctx: Context, pkg: String) {
        if (installed) return
        installed = true
        appCtx = ctx.applicationContext ?: ctx
        callerPkg = pkg

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaRecorder::class.java, "setVideoSource", Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        val src = param.args[0] as? Int ?: return
                        if (src == MediaRecorder.VideoSource.CAMERA) {
                            param.args[0] = MediaRecorder.VideoSource.SURFACE
                            patched.add(param.thisObject as MediaRecorder)
                            XposedBridge.log("$TAG: setVideoSource CAMERA→SURFACE")
                        }
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaRecorder::class.java, "setCamera", android.hardware.Camera::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        // HAL CameraSource would record the real sensor, not virtual preview.
                        param.result = null
                        patched.add(param.thisObject as MediaRecorder)
                        XposedBridge.log("$TAG: setCamera skipped (virtual SURFACE path)")
                    }
                }
            )
        }

        // AOSP VideoModule unlocks the Camera before setCamera. If we skip setCamera
        // but allow unlock, the Camera handle becomes unusable (getParameters fails).
        runCatching {
            XposedHelpers.findAndHookMethod(
                android.hardware.Camera::class.java, "unlock",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        param.result = null
                        XposedBridge.log("$TAG: Camera.unlock skipped")
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                android.hardware.Camera::class.java, "reconnect",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        param.result = null
                        XposedBridge.log("$TAG: Camera.reconnect skipped")
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                android.hardware.Camera::class.java, "lock",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        param.result = null
                        XposedBridge.log("$TAG: Camera.lock skipped")
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaRecorder::class.java, "prepare",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        val mr = param.thisObject as? MediaRecorder ?: return
                        if (!patched.contains(mr)) return
                        // Prefer MediaRecorder.getSurface() (post-prepare) over
                        // createPersistentInputSurface — goldfish encoder got 0 frames
                        // from the persistent surface path.
                        attachRecorderSurface(mr)
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                MediaRecorder::class.java, "start",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!shouldInject()) return
                        val mr = param.thisObject as? MediaRecorder ?: return
                        startRecordDecoder(mr)
                    }
                }
            )
        }

        for (name in listOf("stop", "reset", "release")) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    MediaRecorder::class.java, name,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val mr = param.thisObject as? MediaRecorder ?: return
                            detachVirtualSurface(mr)
                        }
                    }
                )
            }
        }

        XposedBridge.log("$TAG: MediaRecorder capture hooks installed in $pkg")
    }

    private fun shouldInject(): Boolean {
        val c = appCtx ?: return false
        return CameraInjectGate.shouldInject(c, callerPkg)
    }

    private fun attachRecorderSurface(mr: MediaRecorder) {
        if (surfaces.containsKey(mr)) return
        val ctx = appCtx ?: return
        if (!CameraInjectGate.isProcessForeground(ctx)) return
        try {
            StillFramePusher.stopCachePump()
            val surf = mr.surface // getSurface() after prepare
            if (surf == null || !surf.isValid) {
                XposedBridge.log("$TAG: MediaRecorder.getSurface invalid")
                return
            }
            surfaces[mr] = surf
            XposedBridge.log("$TAG: MediaRecorder.getSurface attached (feed on start)")
        } catch (t: Throwable) {
            Log.w(TAG, "attachRecorderSurface failed: ${t.message}")
            XposedBridge.log("$TAG: attachRecorderSurface failed: ${t.message}")
        }
    }

    private fun startRecordDecoder(mr: MediaRecorder) {
        val surf = surfaces[mr] ?: return
        val ctx = appCtx ?: return
        try {
            activeRecordSurfaces.add(surf)
            CameraInjectionSession.restart(
                InjectionOutputs(
                    recordSurfaces = activeRecordSurfaces().toList(),
                    tag = TAG
                )
            )
            XposedBridge.log("$TAG: record surface bound via injection session")
        } catch (t: Throwable) {
            Log.w(TAG, "startRecordDecoder failed: ${t.message}")
            XposedBridge.log("$TAG: startRecordDecoder failed: ${t.message}")
        }
    }

    private fun detachVirtualSurface(mr: MediaRecorder) {
        surfaces[mr]?.let { activeRecordSurfaces.remove(it) }
        // Do not release MediaRecorder-owned getSurface(); only clear our ref.
        surfaces.remove(mr)
        patched.remove(mr)
        val ctx = appCtx
        if (ctx != null && CameraInjectGate.isProcessForeground(ctx)) {
            StillFramePusher.startCachePump(ctx, tag = TAG)
        }
    }
}

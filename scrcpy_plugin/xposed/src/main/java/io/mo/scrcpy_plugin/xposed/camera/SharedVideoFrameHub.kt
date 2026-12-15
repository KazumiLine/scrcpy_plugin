package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.util.Log
import io.mo.scrcpy_plugin.xposed.camera.gl.GlFrameCompositor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide singleton: one [XposedVideoReader] and one decode pipeline.
 */
object SharedVideoFrameHub {

    private const val TAG = "ScrcpyPlugin-VHub"

    private val lock = Any()
    @Volatile private var appCtx: Context? = null
    @Volatile private var reader: XposedVideoReader? = null
    @Volatile private var decoder: VideoFrameDecoder? = null
    @Volatile private var compositor: GlFrameCompositor? = null
    @Volatile private var imageReaderInjector: ImageReaderInjector? = null
    @Volatile private var currentOutputs: InjectionOutputs? = null
    @Volatile private var shouldContinue: (() -> Boolean)? = null

    private val nv21Listeners = CopyOnWriteArrayList<Nv21Listener>()
    private val running = AtomicBoolean(false)

    data class Nv21Listener(val id: String, val callback: (ByteArray, Int, Int) -> Unit)

    fun getReader(ctx: Context): XposedVideoReader {
        synchronized(lock) {
            if (appCtx == null) appCtx = ctx.applicationContext ?: ctx
            return reader ?: XposedVideoReader(appCtx!!).also { reader = it }
        }
    }

    fun addNv21Listener(id: String, callback: (ByteArray, Int, Int) -> Unit): Nv21Listener {
        val listener = Nv21Listener(id, callback)
        nv21Listeners.add(listener)
        return listener
    }

    fun removeNv21Listener(listener: Nv21Listener) {
        nv21Listeners.remove(listener)
    }

    /** Stop-before-start: tear down existing decode, bind new outputs, start fresh. */
    fun restart(
        ctx: Context,
        outputs: InjectionOutputs,
        continueCheck: () -> Boolean
    ) {
        synchronized(lock) {
            stopLocked()
            appCtx = ctx.applicationContext ?: ctx
            currentOutputs = outputs
            shouldContinue = continueCheck
            startLocked(outputs)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    fun isRunning(): Boolean = running.get()

    fun latestNv21Copy(): ByteArray? = decoder?.latestNv21Copy()

    fun nv21Size(): Pair<Int, Int> = decoder?.nv21Size() ?: (0 to 0)

    private fun stopLocked() {
        running.set(false)
        decoder?.stop()
        decoder = null
        compositor?.stop()
        compositor = null
        imageReaderInjector?.stop()
        imageReaderInjector = null
        GlNv21CompositorBridge.release()
        currentOutputs = null
        shouldContinue = null
    }

    private fun startLocked(outputs: InjectionOutputs) {
        val ctx = appCtx ?: return
        val vr = getReader(ctx)
        val tag = outputs.tag
        val continueCheck = shouldContinue ?: { true }

        when {
            outputs.needsBufferDecode -> startBufferPath(ctx, vr, outputs, continueCheck, tag)
            outputs.hasSurfaceOutputs -> startSurfacePath(ctx, vr, outputs, continueCheck, tag)
            else -> {
                Log.w(tag, "hub: no outputs to start")
                return
            }
        }
        running.set(true)
        Log.i(
            tag,
            "hub started buffer=${outputs.needsBufferDecode} surfaces=${outputs.hasSurfaceOutputs} " +
                "nv21=${outputs.needNv21}"
        )
    }

    private fun startSurfacePath(
        ctx: Context,
        vr: XposedVideoReader,
        outputs: InjectionOutputs,
        continueCheck: () -> Boolean,
        tag: String
    ) {
        val comp = GlFrameCompositor { invalid ->
            Log.i(tag, "surface invalid: $invalid")
            CameraInjectionSession.onSurfaceInvalid(invalid)
        }
        compositor = comp

        val targets = buildList {
            outputs.previewSurface?.takeIf { it.isValid }?.let {
                add(GlFrameCompositor.OutputTarget(it, monotonicPts = false))
            }
            for (rec in outputs.recordSurfaces) {
                if (rec.isValid) {
                    add(GlFrameCompositor.OutputTarget(rec, monotonicPts = true))
                }
            }
        }
        comp.setOutputs(targets)

        val decodeSurface = comp.awaitDecodeSurface() ?: run {
            Log.w(tag, "hub: compositor decode surface unavailable")
            comp.stop()
            compositor = null
            return
        }

        vr.meta?.let { comp.notifyFrameSize(it.width, it.height) }

        val dec = VideoFrameDecoder(
            reader = vr,
            outputSurface = decodeSurface,
            onNv21 = null,
            shouldContinue = continueCheck,
            closeReaderOnStop = false,
            onOutputSizeChanged = { w, h -> compositor?.notifyFrameSize(w, h) }
        )
        decoder = dec
        dec.start()
    }

    private fun startBufferPath(
        ctx: Context,
        vr: XposedVideoReader,
        outputs: InjectionOutputs,
        continueCheck: () -> Boolean,
        tag: String
    ) {
        val ir = outputs.imageReader
        if (ir != null && ir.surface.isValid) {
            val inj = ImageReaderInjector()
            imageReaderInjector = inj
            if (!inj.startFromHub(ctx, vr, ir.surface, ir.width, ir.height, ir.format, tag)) {
                imageReaderInjector = null
            }
        } else if (outputs.needNv21) {
            val dec = VideoFrameDecoder(
                reader = vr,
                outputSurface = null,
                onNv21 = { data, w, h ->
                    StillFramePusher.updateCache(data, w, h)
                    for (listener in nv21Listeners) {
                        try {
                            listener.callback(data, w, h)
                        } catch (t: Throwable) {
                            Log.w(TAG, "nv21 listener ${listener.id}: ${t.message}")
                        }
                    }
                },
                shouldContinue = continueCheck,
                closeReaderOnStop = false
            )
            decoder = dec
            dec.start()
        }

        if (outputs.hasSurfaceOutputs) {
            GlNv21CompositorBridge.bind(outputs, tag)
        }
    }
}

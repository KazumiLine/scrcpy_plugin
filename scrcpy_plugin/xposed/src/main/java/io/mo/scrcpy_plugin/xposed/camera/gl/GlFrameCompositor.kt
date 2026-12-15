package io.mo.scrcpy_plugin.xposed.camera.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Renders decoded video to one or more app [Surface]s on a single GL thread.
 * Input: external OES texture updated by MediaCodec decode [SurfaceTexture].
 */
class GlFrameCompositor(
    private val onSurfaceInvalid: (Surface) -> Unit = {}
) {
    data class OutputTarget(
        val surface: Surface,
        val monotonicPts: Boolean = false
    )

    private val running = AtomicBoolean(false)
    private val frameAvailable = AtomicBoolean(false)
    @Volatile private var glThread: Thread? = null

    @Volatile private var decodeSurface: Surface? = null
  private val decodeSurfaceLatch = AtomicReference<CountDownLatch?>(null)

    @Volatile private var inputTexture: SurfaceTexture? = null
    @Volatile private var oesTextureId: Int = -1

    private val outputs = ArrayList<OutputTarget>()
    private val outputLock = Any()

    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private val eglSurfaces = LinkedHashMap<Surface, EGLSurface>()

    private var program = 0
    private var aPositionLoc = -1
    private var aTextureCoordLoc = -1
    private var uMvpMatrixLoc = -1
    private var uStMatrixLoc = -1

    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16)
    private lateinit var vertexBuffer: FloatBuffer
    private lateinit var texBuffer: FloatBuffer

    private var srcWidth = 0
    private var srcHeight = 0
    private var ptsBaseNs = -1L

    /** Blocks until the GL thread exposes a [Surface] for MediaCodec decode output. */
    fun awaitDecodeSurface(timeoutMs: Long = 3000L): Surface? {
        val latch = CountDownLatch(1)
        decodeSurfaceLatch.set(latch)
        start()
        return if (latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            decodeSurface
        } else {
            Log.w(TAG, "decode surface timeout")
            null
        }
    }

    fun setOutputs(targets: List<OutputTarget>) {
        synchronized(outputLock) {
            outputs.clear()
            outputs.addAll(targets.filter { it.surface.isValid })
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        glThread = thread(name = "scrcpy-gl-comp", isDaemon = true) {
            try {
                runLoop()
            } catch (t: Throwable) {
                Log.w(TAG, "GL loop ended: ${t.message}")
            } finally {
                releaseGl()
                running.set(false)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        glThread?.interrupt()
        glThread = null
        frameAvailable.set(false)
        decodeSurface = null
    }

    fun notifyFrameSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            srcWidth = width
            srcHeight = height
        }
    }

    private fun runLoop() {
        if (!initEglCore()) {
            Log.w(TAG, "EGL core init failed")
            decodeSurfaceLatch.getAndSet(null)?.countDown()
            return
        }
        initShaders()
        initBuffers()
        Matrix.setIdentityM(stMatrix, 0)
        createDecodeSurfaceOnGlThread()
        decodeSurfaceLatch.getAndSet(null)?.countDown()

        while (running.get() && !Thread.currentThread().isInterrupted) {
            pruneInvalidOutputs()
            if (eglSurfaces.isEmpty() && outputs.isEmpty()) {
                Thread.sleep(20)
                continue
            }

            if (frameAvailable.compareAndSet(true, false)) {
                try {
                    inputTexture?.updateTexImage()
                    inputTexture?.getTransformMatrix(stMatrix)
                } catch (t: Throwable) {
                    Log.w(TAG, "updateTexImage: ${t.message}")
                    continue
                }
                if (srcWidth > 0 && srcHeight > 0) {
                    drawToAllOutputs()
                }
            } else {
                Thread.sleep(10)
            }
        }
    }

    private fun createDecodeSurfaceOnGlThread() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameterf(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat()
        )
        GLES20.glTexParameterf(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat()
        )
        val st = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener { frameAvailable.set(true) }
        }
        inputTexture = st
        decodeSurface = Surface(st)
    }

    private fun pruneInvalidOutputs() {
        val invalid = eglSurfaces.keys.filter { !it.isValid }
        for (surf in invalid) {
            onSurfaceInvalid(surf)
            destroyEglSurface(surf)
        }
        synchronized(outputLock) {
            outputs.removeAll { !it.surface.isValid }
        }
    }

    private fun initEglCore(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) return false

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: return false

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) return false

        val pbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        return EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
    }

    private fun ensureOutputSurfaces() {
        val current = synchronized(outputLock) { outputs.toList() }
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: return

        val validSurfaces = current.filter { it.surface.isValid }.map { it.surface }.toSet()
        for (s in eglSurfaces.keys.toList()) {
            if (s !in validSurfaces) destroyEglSurface(s)
        }
        for (target in current) {
            val s = target.surface
            if (!s.isValid || eglSurfaces.containsKey(s)) continue
            val surf = EGL14.eglCreateWindowSurface(
                eglDisplay, config, s, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (surf != null && surf != EGL14.EGL_NO_SURFACE) {
                eglSurfaces[s] = surf
            }
        }
    }

    private fun destroyEglSurface(surface: Surface) {
        val eglSurf = eglSurfaces.remove(surface) ?: return
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, eglSurf)
        }
    }

    private fun drawToAllOutputs() {
        ensureOutputSurfaces()
        val targets = synchronized(outputLock) { outputs.toList() }
        for (target in targets) {
            val surf = target.surface
            if (!surf.isValid) continue
            val eglSurf = eglSurfaces[surf] ?: continue
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)) continue

            val dims = IntArray(2)
            EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_WIDTH, dims, 0)
            EGL14.eglQuerySurface(eglDisplay, eglSurf, EGL14.EGL_HEIGHT, dims, 1)
            GLES20.glViewport(0, 0, dims[0], dims[1])
            updateMvpMatrix(srcWidth, srcHeight, dims[0].toFloat(), dims[1].toFloat())
            drawOesFrame()

            val ptsNs = if (target.monotonicPts) {
                val now = SystemClock.elapsedRealtimeNanos()
                if (ptsBaseNs < 0L) ptsBaseNs = now
                now
            } else {
                System.nanoTime()
            }
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurf, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurf)
        }
    }

    private fun updateMvpMatrix(srcW: Int, srcH: Int, viewportW: Float, viewportH: Float) {
        if (srcW <= 0 || srcH <= 0 || viewportW <= 0 || viewportH <= 0) return
        val rotation = TransformState.rotationDegrees()
        val effRatio = if (rotation % 180 == 0) srcW.toFloat() / srcH else srcH.toFloat() / srcW
        val dstRatio = viewportW / viewportH
        Matrix.setIdentityM(mvpMatrix, 0)
        if (effRatio > dstRatio) {
            Matrix.scaleM(mvpMatrix, 0, effRatio / dstRatio, 1f, 1f)
        } else {
            Matrix.scaleM(mvpMatrix, 0, 1f, dstRatio / effRatio, 1f)
        }
        Matrix.rotateM(mvpMatrix, 0, -rotation.toFloat(), 0f, 0f, 1f)
        if (TransformState.isMirrored()) {
            Matrix.scaleM(mvpMatrix, 0, -1f, 1f, 1f)
        }
    }

    private fun initShaders() {
        val vs = """
            attribute vec4 aPosition;
            attribute vec2 aTextureCoord;
            varying vec2 vTextureCoord;
            uniform mat4 uSTMatrix;
            uniform mat4 uMVPMatrix;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * vec4(aTextureCoord, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() { gl_FragColor = texture2D(sTexture, vTextureCoord); }
        """.trimIndent()
        program = GLES20.glCreateProgram().apply {
            GLES20.glAttachShader(this, loadShader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(this, loadShader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(this)
        }
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureCoordLoc = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uSTMatrix")
    }

    private fun loadShader(type: Int, code: String): Int =
        GLES20.glCreateShader(type).apply {
            GLES20.glShaderSource(this, code)
            GLES20.glCompileShader(this)
        }

    private fun initBuffers() {
        vertexBuffer = ByteBuffer.allocateDirect(48).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 0f, 1f, -1f, 0f, -1f, 1f, 0f, 1f, 1f, 0f))
            position(0)
        }
        texBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }
    }

    private fun drawOesFrame() {
        if (oesTextureId < 0) return
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 3, GLES20.GL_FLOAT, false, 12, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aTextureCoordLoc)
        GLES20.glVertexAttribPointer(aTextureCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texBuffer)
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTextureCoordLoc)
    }

    private fun releaseGl() {
        try {
            decodeSurface?.release()
            decodeSurface = null
            if (oesTextureId >= 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = -1
            }
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            for (surf in eglSurfaces.values.toList()) {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(eglDisplay, surf)
                }
            }
            eglSurfaces.clear()
            inputTexture?.release()
            inputTexture = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "ScrcpyPlugin-GlComp"
    }
}

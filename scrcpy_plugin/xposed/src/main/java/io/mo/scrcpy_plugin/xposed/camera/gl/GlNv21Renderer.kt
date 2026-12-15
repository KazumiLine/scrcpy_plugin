package io.mo.scrcpy_plugin.xposed.camera.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Renders NV21 frames to one or more [Surface]s on a dedicated GL thread.
 */
class GlNv21Renderer(
    private val onSurfaceInvalid: (Surface) -> Unit = {}
) {
    data class OutputTarget(
        val surface: Surface,
        val monotonicPts: Boolean = false
    )

    private data class PendingFrame(val nv21: ByteArray, val width: Int, val height: Int)

    private val running = AtomicBoolean(false)
    @Volatile private var glThread: Thread? = null
    private val frameQueue = ConcurrentLinkedQueue<PendingFrame>()

    private val outputs = ArrayList<OutputTarget>()
    private val outputLock = Any()

    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private val eglSurfaces = LinkedHashMap<Surface, EGLSurface>()

    private var yTextureId = -1
    private var uvTextureId = -1
    private var program = 0
    private var aPositionLoc = -1
    private var aTextureCoordLoc = -1
    private var uMvpMatrixLoc = -1
    private var uYTextureLoc = -1
    private var uUvTextureLoc = -1

    private val mvpMatrix = FloatArray(16)
    private lateinit var vertexBuffer: FloatBuffer
    private lateinit var texBuffer: FloatBuffer
    private var ptsBaseNs = -1L

    fun setOutputs(targets: List<OutputTarget>) {
        synchronized(outputLock) {
            outputs.clear()
            outputs.addAll(targets.filter { it.surface.isValid })
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        glThread = thread(name = "scrcpy-gl-nv21", isDaemon = true) {
            try {
                runLoop()
            } catch (t: Throwable) {
                Log.w(TAG, "NV21 GL loop ended: ${t.message}")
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
        frameQueue.clear()
    }

    fun drawNv21(nv21: ByteArray, width: Int, height: Int) {
        if (!running.get() || width <= 0 || height <= 0) return
        frameQueue.offer(PendingFrame(nv21.clone(), width, height))
        while (frameQueue.size > 2) {
            frameQueue.poll()
        }
    }

    private fun runLoop() {
        if (!initEglCore()) return
        initShaders()
        initBuffers()
        genTextures()

        while (running.get() && !Thread.currentThread().isInterrupted) {
            pruneInvalidOutputs()
            val frame = frameQueue.poll()
            if (frame == null) {
                Thread.sleep(10)
                continue
            }
            uploadNv21(frame.nv21, frame.width, frame.height)
            drawToAllOutputs(frame.width, frame.height)
        }
    }

    private fun genTextures() {
        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        yTextureId = ids[0]
        uvTextureId = ids[1]
        for (id in ids) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
    }

    private fun uploadNv21(nv21: ByteArray, width: Int, height: Int) {
        val ySize = width * height
        if (nv21.size < ySize + ySize / 2) return
        val yBuf = ByteBuffer.wrap(nv21, 0, ySize)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yTextureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            width, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, yBuf
        )
        val uvW = width / 2
        val uvH = height / 2
        val uvBuf = ByteBuffer.wrap(nv21, ySize, uvW * uvH * 2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvTextureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
            uvW, uvH, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uvBuf
        )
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
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, EGL14.EGL_NONE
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
        val valid = current.filter { it.surface.isValid }.map { it.surface }.toSet()
        for (s in eglSurfaces.keys.toList()) {
            if (s !in valid) destroyEglSurface(s)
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

    private fun drawToAllOutputs(srcW: Int, srcH: Int) {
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
            updateMvpMatrix(srcW, srcH, dims[0].toFloat(), dims[1].toFloat())
            drawYuvFrame()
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
            uniform mat4 uMVPMatrix;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = aTextureCoord;
            }
        """.trimIndent()
        val fs = """
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform sampler2D yTexture;
            uniform sampler2D uvTexture;
            void main() {
                float y = texture2D(yTexture, vTextureCoord).r;
                vec2 uv = texture2D(uvTexture, vTextureCoord).ra;
                float u = uv.x - 0.5;
                float v = uv.y - 0.5;
                float r = y + 1.402 * v;
                float g = y - 0.344 * u - 0.714 * v;
                float b = y + 1.772 * u;
                gl_FragColor = vec4(r, g, b, 1.0);
            }
        """.trimIndent()
        program = GLES20.glCreateProgram().apply {
            GLES20.glAttachShader(this, loadShader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(this, loadShader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(this)
        }
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureCoordLoc = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uYTextureLoc = GLES20.glGetUniformLocation(program, "yTexture")
        uUvTextureLoc = GLES20.glGetUniformLocation(program, "uvTexture")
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
            put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))
            position(0)
        }
    }

    private fun drawYuvFrame() {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yTextureId)
        GLES20.glUniform1i(uYTextureLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvTextureId)
        GLES20.glUniform1i(uUvTextureLoc, 1)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 3, GLES20.GL_FLOAT, false, 12, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aTextureCoordLoc)
        GLES20.glVertexAttribPointer(aTextureCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texBuffer)
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTextureCoordLoc)
    }

    private fun releaseGl() {
        try {
            if (yTextureId >= 0) GLES20.glDeleteTextures(2, intArrayOf(yTextureId, uvTextureId), 0)
            if (program != 0) GLES20.glDeleteProgram(program)
            for (surf in eglSurfaces.values.toList()) {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglDestroySurface(eglDisplay, surf)
            }
            eglSurfaces.clear()
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "ScrcpyPlugin-GlNv21"
    }
}

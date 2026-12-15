package io.mo.scrcpy_plugin.cameradetector

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.util.Collections

/**
 * Minimal Camera2 preview app to verify Scrcpy Plugin virtual camera injection.
 */
class MainActivity : ComponentActivity() {

    private lateinit var status: TextView
    private lateinit var textureView: TextureView
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openCamera()
        else Toast.makeText(this, "CAMERA permission required", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            setPadding(32, 32, 32, 16)
            textSize = 14f
            text = buildString {
                appendLine("Camera Detector")
                appendLine("验证 Scrcpy Plugin 视频上行是否注入到 Camera2 预览。")
                appendLine("LSPosed scope: 本 App + android + system")
                appendLine("需 INTERNET 權限以連線 video fanout")
                appendLine("PC: python -m scrcpy_video_client --source pattern:testsrc")
            }
        }
        textureView = TextureView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val startBtn = Button(this).apply {
            text = "Start Camera2 Preview"
            setOnClickListener { ensurePermissionAndOpen() }
        }
        val stopBtn = Button(this).apply {
            text = "Stop"
            setOnClickListener { closeCamera() }
        }
        val statusScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.height = (160 * resources.displayMetrics.density).toInt() }
            addView(status)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            addView(statusScroll)
            addView(textureView)
            addView(startBtn)
            addView(stopBtn)
        }
        setContentView(root)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                appendStatus("Surface ready ${w}x${h}")
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    override fun onResume() {
        super.onResume()
        startBg()
    }

    override fun onPause() {
        closeCamera()
        stopBg()
        super.onPause()
    }

    private fun appendStatus(msg: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            status.append("\n$msg")
        } else {
            mainHandler.post { status.append("\n$msg") }
        }
    }

    private fun ensurePermissionAndOpen() {
        when {
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED -> openCamera()
            else -> permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun openCamera() {
        val st = textureView.surfaceTexture
        if (st == null) {
            Toast.makeText(this, "Surface not ready", Toast.LENGTH_SHORT).show()
            return
        }
        if (cameraDevice != null) {
            appendStatus("Camera already open")
            return
        }
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        val cameraId = cm.cameraIdList.firstOrNull { id ->
            val facing = cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING)
            facing == CameraCharacteristics.LENS_FACING_FRONT ||
                facing == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull()
        if (cameraId == null) {
            appendStatus("No camera found")
            return
        }
        val chars = cm.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = map?.getOutputSizes(SurfaceTexture::class.java)?.firstOrNull()
            ?: Size(1280, 720)
        st.setDefaultBufferSize(size.width, size.height)
        appendStatus("Opening camera $cameraId ${size.width}x${size.height}")

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                val surface = Surface(st)
                camera.createCaptureSession(
                    Collections.singletonList(surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                    .apply { addTarget(surface) }
                                    .build()
                                s.setRepeatingRequest(req, null, bgHandler)
                                appendStatus("Preview started — expect virtual feed if uplink connected")
                            } catch (t: Throwable) {
                                appendStatus("setRepeatingRequest failed: ${t.message}")
                            }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            appendStatus("Configure failed")
                        }
                    },
                    bgHandler
                )
            }
            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                cameraDevice = null
                appendStatus("Camera disconnected")
            }
            override fun onError(camera: CameraDevice, error: Int) {
                appendStatus("Camera error $error")
                camera.close()
                cameraDevice = null
            }
        }, bgHandler)
    }

    private fun closeCamera() {
        runCatching { session?.close() }
        session = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        appendStatus("Camera closed")
    }

    private fun startBg() {
        if (bgThread != null) return
        bgThread = HandlerThread("cam-bg").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBg() {
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }
}

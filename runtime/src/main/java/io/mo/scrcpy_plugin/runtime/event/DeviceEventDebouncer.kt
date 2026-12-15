package io.mo.scrcpy_plugin.runtime.event

import android.os.Handler
import android.os.Looper
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import java.util.concurrent.ConcurrentHashMap

class DeviceEventDebouncer(
    private val closeDebounceMs: Long = CLOSE_DEBOUNCE_MS,
    private val emit: (DeviceEvent) -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper())
) {
    data class Snapshot(
        val micActive: Boolean,
        val cameraActive: Boolean,
        val micPackage: String?,
        val cameraPackage: String?
    )

    private data class Lane(
        var demand: Int = 0,
        var emittedActive: Boolean = false,
        var pendingClose: Runnable? = null,
        var lastPackage: String? = null
    )

    private val lanes = ConcurrentHashMap<String, Lane>()

    @Volatile private var micActive = false
    @Volatile private var cameraActive = false
    @Volatile private var micPackage: String? = null
    @Volatile private var cameraPackage: String? = null

    fun snapshot(): Snapshot = Snapshot(
        micActive = micActive,
        cameraActive = cameraActive,
        micPackage = micPackage,
        cameraPackage = cameraPackage
    )

    fun submit(event: DeviceEvent) {
        when (event.type) {
            DeviceEvent.TYPE_MIC, DeviceEvent.TYPE_CAMERA -> Unit
            else -> {
                emit(event)
                return
            }
        }
        when (event.action) {
            DeviceEvent.ACTION_OPEN -> onOpen(event)
            DeviceEvent.ACTION_CLOSE -> onClose(event)
            else -> emit(event)
        }
    }

    fun shutdown() {
        handler.post {
            lanes.values.forEach { lane ->
                lane.pendingClose?.let { handler.removeCallbacks(it) }
                lane.pendingClose = null
            }
            lanes.clear()
            micActive = false
            cameraActive = false
            micPackage = null
            cameraPackage = null
        }
    }

    /** Demo / test: mark lanes active without hook ingest. */
    fun seedDemo(mic: Boolean, camera: Boolean, pkg: String = "runtime.demo") {
        handler.post {
            if (mic) {
                micActive = true
                micPackage = pkg
                lanes.getOrPut(DeviceEvent.TYPE_MIC) { Lane() }.apply {
                    demand = 1
                    emittedActive = true
                    lastPackage = pkg
                }
            }
            if (camera) {
                cameraActive = true
                cameraPackage = pkg
                lanes.getOrPut(DeviceEvent.TYPE_CAMERA) { Lane() }.apply {
                    demand = 1
                    emittedActive = true
                    lastPackage = pkg
                }
            }
        }
    }

    private fun onOpen(event: DeviceEvent) {
        handler.post {
            val lane = lanes.getOrPut(event.type) { Lane() }
            lane.pendingClose?.let { handler.removeCallbacks(it) }
            lane.pendingClose = null
            lane.demand += 1
            lane.lastPackage = event.packageName
            if (!lane.emittedActive) {
                lane.emittedActive = true
                rememberActive(event.type, active = true, pkg = event.packageName)
                emit(event)
            }
        }
    }

    private fun onClose(event: DeviceEvent) {
        handler.post {
            val lane = lanes.getOrPut(event.type) { Lane() }
            if (lane.demand <= 0) return@post
            lane.demand -= 1
            if (lane.demand > 0) return@post
            lane.pendingClose?.let { handler.removeCallbacks(it) }
            val pending = Runnable {
                val cur = lanes[event.type] ?: return@Runnable
                cur.pendingClose = null
                if (cur.demand != 0 || !cur.emittedActive) return@Runnable
                cur.emittedActive = false
                rememberActive(event.type, active = false, pkg = null)
                emit(event.copy(ts = System.currentTimeMillis()))
            }
            lane.pendingClose = pending
            handler.postDelayed(pending, closeDebounceMs)
        }
    }

    private fun rememberActive(type: String, active: Boolean, pkg: String?) {
        when (type) {
            DeviceEvent.TYPE_MIC -> {
                micActive = active
                micPackage = pkg
            }
            DeviceEvent.TYPE_CAMERA -> {
                cameraActive = active
                cameraPackage = pkg
            }
        }
    }

    companion object {
        const val CLOSE_DEBOUNCE_MS = 600L
    }
}

package io.mo.scrcpy_plugin.event

import android.os.Handler
import android.os.Looper
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * Coalesce mic/camera open|close before PC downlink.
 *
 * Mirrors iOS [GatewayCoordinator] demand + close debounce:
 * - open: cancel pending close; emit only on 0→1
 * - close: drop if already idle; emit only after [closeDebounceMs] at demand 0
 * - stop()+release() (or Native idle spam) collapse into one delayed close
 */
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

    private fun onOpen(event: DeviceEvent) {
        handler.post {
            val lane = lanes.getOrPut(event.type) { Lane() }
            lane.pendingClose?.let {
                handler.removeCallbacks(it)
                PluginLog.b("Events") {
                    "debounce cancel ${event.type}.close (re-open pkg=${event.packageName})"
                }
            }
            lane.pendingClose = null
            lane.demand += 1
            lane.lastPackage = event.packageName
            if (!lane.emittedActive) {
                lane.emittedActive = true
                rememberActive(event.type, active = true, pkg = event.packageName)
                PluginLog.b("Events") {
                    "debounce emit ${event.type}.open demand=${lane.demand} pkg=${event.packageName}"
                }
                emit(event)
            } else {
                PluginLog.b("Events") {
                    "debounce suppress ${event.type}.open demand=${lane.demand} pkg=${event.packageName}"
                }
            }
        }
    }

    private fun onClose(event: DeviceEvent) {
        handler.post {
            val lane = lanes.getOrPut(event.type) { Lane() }
            if (lane.demand <= 0) {
                PluginLog.b("Events") {
                    "debounce drop ${event.type}.close (already idle) pkg=${event.packageName}"
                }
                return@post
            }
            lane.demand -= 1
            if (lane.demand > 0) {
                PluginLog.b("Events") {
                    "debounce hold ${event.type}.close demand=${lane.demand} pkg=${event.packageName}"
                }
                return@post
            }
            lane.pendingClose?.let { handler.removeCallbacks(it) }
            val pending = Runnable {
                val cur = lanes[event.type] ?: return@Runnable
                cur.pendingClose = null
                if (cur.demand != 0 || !cur.emittedActive) return@Runnable
                cur.emittedActive = false
                rememberActive(event.type, active = false, pkg = null)
                PluginLog.b("Events") {
                    "debounce emit ${event.type}.close (idle ${closeDebounceMs}ms) pkg=${event.packageName}"
                }
                emit(event.copy(ts = System.currentTimeMillis()))
            }
            lane.pendingClose = pending
            PluginLog.b("Events") {
                "debounce schedule ${event.type}.close in ${closeDebounceMs}ms pkg=${event.packageName}"
            }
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
        /** Match iOS GatewayCoordinator.closeDebounce; slightly longer for stop+release bursts. */
        const val CLOSE_DEBOUNCE_MS = 600L
    }
}

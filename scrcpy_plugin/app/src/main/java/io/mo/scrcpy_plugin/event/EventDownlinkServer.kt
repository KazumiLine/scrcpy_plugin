package io.mo.scrcpy_plugin.event

import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Hook ingest (127.0.0.1:27188) + debounced routing to SCP2 mux sinks on uplink sockets.
 *
 * PC events travel on the mic/camera uplink channels (no separate abstract socket).
 */
class EventDownlinkServer {

    private val running = AtomicBoolean(false)

    @Volatile private var ingestServer: ServerSocket? = null
    @Volatile private var ingestAcceptThread: Thread? = null

    private val micMuxSink = AtomicReference<MuxDownlinkSink?>(null)
    private val cameraMuxSink = AtomicReference<MuxDownlinkSink?>(null)

    private val debouncer = DeviceEventDebouncer(
        emit = { event -> publishDebounced(event) }
    )

    fun setMicMuxSink(sink: MuxDownlinkSink?) {
        micMuxSink.set(sink)
    }

    fun setCameraMuxSink(sink: MuxDownlinkSink?) {
        cameraMuxSink.set(sink)
    }

    fun micStatusSnapshotBytes(): ByteArray =
        micStatusSnapshotJson().toByteArray(StandardCharsets.UTF_8)

    fun cameraStatusSnapshotBytes(): ByteArray =
        cameraStatusSnapshotJson().toByteArray(StandardCharsets.UTF_8)

    fun micStatusSnapshotJson(): String {
        val s = debouncer.snapshot()
        return DeviceEvent.micStatusSnapshotJson(
            micActive = s.micActive,
            micPackage = s.micPackage
        )
    }

    fun cameraStatusSnapshotJson(): String {
        val s = debouncer.snapshot()
        return DeviceEvent.cameraStatusSnapshotJson(
            cameraActive = s.cameraActive,
            cameraPackage = s.cameraPackage
        )
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startIngestAccept()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        PluginLog.b("Events") { "stopping" }
        debouncer.shutdown()
        micMuxSink.set(null)
        cameraMuxSink.set(null)
        runCatching { ingestServer?.close() }
        ingestServer = null
        ingestAcceptThread?.interrupt()
        ingestAcceptThread = null
    }

    fun publish(event: DeviceEvent) {
        debouncer.submit(event)
    }

    fun publishJson(json: String) {
        val event = DeviceEvent.fromJson(json)
        if (event != null &&
            (event.type == DeviceEvent.TYPE_MIC || event.type == DeviceEvent.TYPE_CAMERA) &&
            (event.action == DeviceEvent.ACTION_OPEN || event.action == DeviceEvent.ACTION_CLOSE)
        ) {
            debouncer.submit(event)
        } else {
            publishJsonRaw(json)
        }
    }

    fun statusSnapshotJson(): String {
        val s = debouncer.snapshot()
        return DeviceEvent.statusSnapshotJson(
            micActive = s.micActive,
            cameraActive = s.cameraActive,
            micPackage = s.micPackage,
            cameraPackage = s.cameraPackage
        )
    }

    private fun publishDebounced(event: DeviceEvent) {
        publishJsonRaw(event.toJson())
    }

    private fun publishJsonRaw(json: String) {
        val payload = json.toByteArray(StandardCharsets.UTF_8)
        val event = DeviceEvent.fromJson(json)
        when (event?.type) {
            DeviceEvent.TYPE_MIC -> {
                micMuxSink.get()?.takeIf { it.isConnected() }?.writeEvent(payload)
                    ?: PluginLog.b("Events") { "drop mic (no mux client): $json" }
            }
            DeviceEvent.TYPE_CAMERA -> {
                cameraMuxSink.get()?.takeIf { it.isConnected() }?.writeEvent(payload)
                    ?: PluginLog.b("Events") { "drop camera (no mux client): $json" }
            }
            else -> PluginLog.b("Events") { "ignore unknown event: $json" }
        }
    }

    private fun startIngestAccept() {
        ingestAcceptThread = thread(name = "scrcpy-events-ingest", isDaemon = true) {
            try {
                val server = ServerSocket(
                    Constants.SCRCPY_EVENTS_INGEST_TCP_PORT,
                    16,
                    InetAddress.getByName("127.0.0.1")
                )
                ingestServer = server
                PluginLog.b("Events") {
                    "ingest listening on 127.0.0.1:${Constants.SCRCPY_EVENTS_INGEST_TCP_PORT}"
                }
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) {
                            PluginLog.b("Events") { "ingest accept failed: ${e.message}" }
                        }
                        break
                    }
                    thread(name = "scrcpy-events-ingest-client", isDaemon = true) {
                        handleIngest(client)
                    }
                }
            } catch (e: Exception) {
                PluginLog.b("Events") { "ingest server error: ${e.message}" }
            } finally {
                runCatching { ingestServer?.close() }
                ingestServer = null
            }
        }
    }

    private fun handleIngest(socket: java.net.Socket) {
        try {
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())
            while (running.get()) {
                val len = input.readInt()
                if (len <= 0 || len > 1_000_000) break
                val buf = ByteArray(len)
                input.readFully(buf)
                val json = String(buf, StandardCharsets.UTF_8)
                PluginLog.b("Events") { "ingest: $json" }
                publishJson(json)
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
        }
    }
}

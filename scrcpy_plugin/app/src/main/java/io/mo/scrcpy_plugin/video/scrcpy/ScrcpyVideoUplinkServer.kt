package io.mo.scrcpy_plugin.video.scrcpy

import android.net.LocalServerSocket
import android.net.LocalSocket
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.ScrcpyMux
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.event.EventDownlinkServer
import io.mo.scrcpy_plugin.event.MuxDownlinkSinkAdapter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Camera uplink + camera events on one socket (SCP2 mux).
 *
 * PC → device: TYPE_STREAM = codec meta or video packet; TYPE_CTRL = JSON status.get
 * Device → PC: TYPE_EVENT / TYPE_STATUS = JSON
 */
class ScrcpyVideoUplinkServer(
    private val eventServer: EventDownlinkServer
) {

    private val running = AtomicBoolean(false)
    private val clientLock = Any()
    @Volatile private var serverSocket: LocalServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientThread: Thread? = null
    @Volatile private var clientSocket: LocalSocket? = null
    @Volatile private var source: ScrcpyVideoUplinkSource? = null
    @Volatile private var packetListener: ((ScrcpyVideoFrame.Media) -> Unit)? = null
    @Volatile private var onLive: (() -> Unit)? = null
    @Volatile private var onIdle: (() -> Unit)? = null
    @Volatile private var onStreamRestart: (() -> Unit)? = null
    @Volatile private var muxSink: MuxDownlinkSinkAdapter? = null

    val isRunning: Boolean get() = running.get()

    fun start(
        target: ScrcpyVideoUplinkSource,
        onPacket: ((ScrcpyVideoFrame.Media) -> Unit)? = null,
        onLiveUplink: (() -> Unit)? = null,
        onUplinkIdle: (() -> Unit)? = null,
        onStreamRestart: (() -> Unit)? = null
    ) {
        packetListener = onPacket
        onLive = onLiveUplink
        onIdle = onUplinkIdle
        this.onStreamRestart = onStreamRestart
        source = target
        if (!running.compareAndSet(false, true)) {
            return
        }
        acceptThread = thread(name = "scrcpy-video-accept", isDaemon = true) {
            try {
                val server = LocalServerSocket(Constants.SCRCPY_VIDEO_UPLINK_SOCKET)
                serverSocket = server
                PluginLog.b("ScrcpyVideo") {
                    "listening on localabstract:${Constants.SCRCPY_VIDEO_UPLINK_SOCKET} (SCP2 mux)"
                }
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) {
                            PluginLog.b("ScrcpyVideo") { "accept failed: ${e.message}" }
                        }
                        break
                    }
                    PluginLog.b("ScrcpyVideo") { "client connected" }
                    closeClient(replacing = true)
                    synchronized(clientLock) {
                        clientSocket = client
                    }
                    source?.setConnected(true)
                    clientThread = thread(name = "scrcpy-video-client", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                PluginLog.b("ScrcpyVideo") { "server error: ${e.message}" }
            } finally {
                running.set(false)
                cleanupSockets()
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            closeClient(replacing = false)
            return
        }
        PluginLog.b("ScrcpyVideo") { "stopping video uplink server" }
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        source?.setConnected(false)
        source = null
        packetListener = null
        onLive = null
        onIdle = null
        onStreamRestart = null
    }

    private fun handleClient(socket: LocalSocket) {
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream)
        val sink = MuxDownlinkSinkAdapter(
            connected = {
                synchronized(clientLock) { clientSocket === socket && running.get() }
            },
            writeFrame = { type, payload ->
                try {
                    ScrcpyMux.writeFrame(output, type, payload)
                    true
                } catch (t: Throwable) {
                    PluginLog.b("ScrcpyVideo") { "mux write failed: ${t.message}" }
                    false
                }
            }
        )
        muxSink = sink
        eventServer.setCameraMuxSink(sink)
        sink.writeStatus(eventServer.cameraStatusSnapshotBytes())

        var metaReceived = false
        try {
            if (!ScrcpyMux.readMagic(input)) {
                PluginLog.b("ScrcpyVideo") { "bad SCP2 magic, closing" }
                return
            }
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val frame = ScrcpyMux.readFrame(input) ?: break
                when (frame.first) {
                    ScrcpyMux.TYPE_STREAM -> {
                        if (!metaReceived) {
                            if (!acceptCodecMeta(frame.second)) {
                                break
                            }
                            metaReceived = true
                        } else if (frame.second.size == 12 &&
                            ScrcpyVideoCodecMeta.parse(frame.second) != null
                        ) {
                            // PC restarted encode on the same mux socket — treat as
                            // a fresh stream instead of a truncated media header.
                            PluginLog.b("ScrcpyVideo") { "codec meta restart on live mux" }
                            source?.clearPacketsKeepMeta()
                            onStreamRestart?.invoke()
                            if (!acceptCodecMeta(frame.second)) {
                                break
                            }
                        } else {
                            handleVideoPacket(frame.second)
                        }
                    }
                    ScrcpyMux.TYPE_CTRL -> handleCtrl(frame.second, sink)
                    else -> PluginLog.b("ScrcpyVideo") {
                        "ignored mux type=${frame.first}"
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                PluginLog.b("ScrcpyVideo") { "client stream ended: ${e.message}" }
            }
        } finally {
            eventServer.setCameraMuxSink(null)
            muxSink = null
            source?.setConnected(false)
            onIdle?.invoke()
            runCatching { socket.close() }
            synchronized(clientLock) {
                if (clientSocket === socket) clientSocket = null
            }
            PluginLog.b("ScrcpyVideo") { "client disconnected" }
        }
    }

    private fun acceptCodecMeta(payload: ByteArray): Boolean {
        if (payload.size != 12) {
            PluginLog.b("ScrcpyVideo") { "invalid codec meta size=${payload.size}" }
            return false
        }
        val meta = ScrcpyVideoCodecMeta.parse(payload) ?: run {
            PluginLog.b("ScrcpyVideo") { "invalid codec meta, closing" }
            return false
        }
        source?.setMeta(meta)
        onLive?.invoke()
        PluginLog.b("ScrcpyVideo") {
            "codec=${meta.codec} ${meta.width}x${meta.height}"
        }
        return true
    }

    private fun handleVideoPacket(packet: ByteArray) {
        if (packet.size < ScrcpyVideoFrame.HEADER_SIZE) {
            PluginLog.b("ScrcpyVideo") { "short video packet ${packet.size}" }
            return
        }
        val header = packet.copyOfRange(0, ScrcpyVideoFrame.HEADER_SIZE)
        when (val parsed = ScrcpyVideoFrame.parseHeaderAndSize(header)) {
            is ScrcpyVideoFrame.ParsedHeader.Session -> {
                source?.offerSession(parsed.width, parsed.height)
                PluginLog.b("ScrcpyVideo") {
                    "session resize ${parsed.width}x${parsed.height}"
                }
            }
            is ScrcpyVideoFrame.ParsedHeader.Media -> {
                val payloadSize = parsed.size
                val expected = ScrcpyVideoFrame.HEADER_SIZE + payloadSize
                if (packet.size < expected) {
                    PluginLog.b("ScrcpyVideo") {
                        "truncated media packet need=$expected got=${packet.size}"
                    }
                    return
                }
                val payload = packet.copyOfRange(
                    ScrcpyVideoFrame.HEADER_SIZE,
                    expected
                )
                val frame = ScrcpyVideoFrame.Media(
                    isConfig = parsed.isConfig,
                    isKeyFrame = parsed.isKeyFrame,
                    pts = parsed.pts,
                    payload = payload
                )
                source?.offerMedia(frame)
                packetListener?.invoke(frame)
            }
            null -> PluginLog.b("ScrcpyVideo") { "invalid frame header" }
        }
    }

    private fun handleCtrl(payload: ByteArray, sink: MuxDownlinkSinkAdapter) {
        val json = String(payload, StandardCharsets.UTF_8)
        val event = DeviceEvent.fromJson(json)
        if (event?.type == DeviceEvent.TYPE_STATUS &&
            event.action == DeviceEvent.ACTION_GET
        ) {
            PluginLog.b("ScrcpyVideo") { "status get (camera mux)" }
            sink.writeStatus(eventServer.cameraStatusSnapshotBytes())
        } else {
            PluginLog.b("ScrcpyVideo") { "ignored ctrl: $json" }
        }
    }

    private fun closeClient(replacing: Boolean = false) {
        val sock: LocalSocket?
        val thread: Thread?
        synchronized(clientLock) {
            sock = clientSocket
            clientSocket = null
            thread = clientThread
            clientThread = null
        }
        eventServer.setCameraMuxSink(null)
        muxSink = null
        runCatching { sock?.close() }
        thread?.interrupt()
        // Wait for the old client thread to finish so it cannot race the new handleClient.
        runCatching { thread?.join(750) }
        if (!replacing && sock != null) {
            source?.setConnected(false)
            onIdle?.invoke()
        }
    }

    private fun cleanupSockets() {
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

package io.mo.scrcpy_plugin.runtime.video

import android.net.LocalServerSocket
import android.net.LocalSocket
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.ScrcpyMux
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import io.mo.scrcpy_plugin.runtime.event.EventDownlinkServer
import io.mo.scrcpy_plugin.runtime.event.MuxDownlinkSinkAdapter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ScrcpyVideoUplinkServer(
    private val eventServer: EventDownlinkServer,
    private val demoMode: Boolean = false
) {
    private val running = AtomicBoolean(false)
    private val clientLock = Any()
    @Volatile private var serverSocket: LocalServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientThread: Thread? = null
    @Volatile private var clientSocket: LocalSocket? = null
    @Volatile private var source: ScrcpyVideoUplinkSource? = null
    @Volatile private var packetListener: ((ScrcpyVideoFrame.Media) -> Unit)? = null

    fun start(
        target: ScrcpyVideoUplinkSource,
        onPacket: ((ScrcpyVideoFrame.Media) -> Unit)? = null
    ) {
        packetListener = onPacket
        source = target
        if (!running.compareAndSet(false, true)) return
        acceptThread = thread(name = "runtime-video-accept", isDaemon = true) {
            try {
                val server = LocalServerSocket(Constants.SCRCPY_VIDEO_UPLINK_SOCKET)
                serverSocket = server
                RuntimeLog.i("Video", "listening localabstract:${Constants.SCRCPY_VIDEO_UPLINK_SOCKET}")
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) RuntimeLog.w("Video", "accept failed: ${e.message}")
                        break
                    }
                    closeClient(replacing = true)
                    synchronized(clientLock) { clientSocket = client }
                    source?.setConnected(true)
                    clientThread = thread(name = "runtime-video-client", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                RuntimeLog.e("Video", "server error: ${e.message}", e)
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
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        source?.setConnected(false)
        source = null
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
                    RuntimeLog.w("Video", "mux write failed: ${t.message}")
                    false
                }
            }
        )
        eventServer.setCameraMuxSink(sink)
        if (demoMode) {
            eventServer.seedDemo(mic = false, camera = true)
        }
        sink.writeStatus(eventServer.cameraStatusSnapshotBytes())

        var metaReceived = false
        try {
            if (!ScrcpyMux.readMagic(input)) {
                RuntimeLog.w("Video", "bad SCP2 magic")
                return
            }
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val frame = ScrcpyMux.readFrame(input) ?: break
                when (frame.first) {
                    ScrcpyMux.TYPE_STREAM -> {
                        if (!metaReceived) {
                            if (!acceptCodecMeta(frame.second)) break
                            metaReceived = true
                        } else {
                            handleVideoPacket(frame.second)
                        }
                    }
                    ScrcpyMux.TYPE_CTRL -> handleCtrl(frame.second, sink)
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            if (running.get()) RuntimeLog.w("Video", "client ended: ${e.message}")
        } finally {
            eventServer.setCameraMuxSink(null)
            runCatching { socket.close() }
            synchronized(clientLock) {
                if (clientSocket === socket) clientSocket = null
            }
            source?.setConnected(false)
        }
    }

    private fun acceptCodecMeta(payload: ByteArray): Boolean {
        if (payload.size != 12) return false
        val meta = ScrcpyVideoCodecMeta.parse(payload) ?: return false
        source?.setMeta(meta)
        RuntimeLog.i("Video", "codec=${meta.codec} ${meta.width}x${meta.height}")
        return true
    }

    private fun handleVideoPacket(packet: ByteArray) {
        if (packet.size < ScrcpyVideoFrame.HEADER_SIZE) return
        val header = packet.copyOfRange(0, ScrcpyVideoFrame.HEADER_SIZE)
        when (val parsed = ScrcpyVideoFrame.parseHeaderAndSize(header)) {
            is ScrcpyVideoFrame.ParsedHeader.Session -> Unit
            is ScrcpyVideoFrame.ParsedHeader.Media -> {
                val expected = ScrcpyVideoFrame.HEADER_SIZE + parsed.size
                if (packet.size < expected) return
                val payload = packet.copyOfRange(ScrcpyVideoFrame.HEADER_SIZE, expected)
                val media = ScrcpyVideoFrame.Media(
                    isConfig = parsed.isConfig,
                    isKeyFrame = parsed.isKeyFrame,
                    pts = parsed.pts,
                    payload = payload
                )
                source?.offerMedia(media)
                packetListener?.invoke(media)
            }
            null -> Unit
        }
    }

    private fun handleCtrl(payload: ByteArray, sink: MuxDownlinkSinkAdapter) {
        val event = DeviceEvent.fromJson(String(payload, StandardCharsets.UTF_8))
        if (event?.type == DeviceEvent.TYPE_STATUS && event.action == DeviceEvent.ACTION_GET) {
            sink.writeStatus(eventServer.cameraStatusSnapshotBytes())
        }
    }

    private fun closeClient(replacing: Boolean) {
        val sock: LocalSocket?
        val thread: Thread?
        synchronized(clientLock) {
            sock = clientSocket
            clientSocket = null
            thread = clientThread
            clientThread = null
        }
        eventServer.setCameraMuxSink(null)
        runCatching { sock?.close() }
        thread?.interrupt()
        if (!replacing && sock != null) source?.setConnected(false)
    }

    private fun cleanupSockets() {
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

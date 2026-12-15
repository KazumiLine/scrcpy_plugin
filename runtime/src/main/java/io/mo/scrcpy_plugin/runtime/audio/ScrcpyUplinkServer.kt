package io.mo.scrcpy_plugin.runtime.audio

import android.net.LocalServerSocket
import android.net.LocalSocket
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.ScrcpyMux
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import io.mo.scrcpy_plugin.runtime.event.EventDownlinkServer
import io.mo.scrcpy_plugin.runtime.event.MuxDownlinkSinkAdapter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ScrcpyUplinkServer(
    private val eventServer: EventDownlinkServer,
    private val demoMode: Boolean = false
) {
    private val running = AtomicBoolean(false)
    private val clientLock = Any()
    @Volatile private var serverSocket: LocalServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientThread: Thread? = null
    @Volatile private var clientSocket: LocalSocket? = null
    @Volatile private var decoder: OpusUplinkDecoder? = null
    @Volatile private var source: ScrcpyUplinkSource? = null

    fun start(target: ScrcpyUplinkSource) {
        source = target
        if (!running.compareAndSet(false, true)) return
        acceptThread = thread(name = "runtime-uplink-accept", isDaemon = true) {
            try {
                val server = LocalServerSocket(Constants.SCRCPY_UPLINK_SOCKET)
                serverSocket = server
                RuntimeLog.i("Uplink", "listening localabstract:${Constants.SCRCPY_UPLINK_SOCKET}")
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) RuntimeLog.w("Uplink", "accept failed: ${e.message}")
                        break
                    }
                    closeClient(replacing = true)
                    synchronized(clientLock) { clientSocket = client }
                    source?.setConnected(true)
                    clientThread = thread(name = "runtime-uplink-client", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                RuntimeLog.e("Uplink", "server error: ${e.message}", e)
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
                    RuntimeLog.w("Uplink", "mux write failed: ${t.message}")
                    false
                }
            }
        )
        eventServer.setMicMuxSink(sink)
        if (demoMode) {
            eventServer.seedDemo(mic = true, camera = false)
        }
        sink.writeStatus(eventServer.micStatusSnapshotBytes())

        val dec = OpusUplinkDecoder { monoPcm ->
            if (monoPcm.isNotEmpty()) source?.offerPcm(monoPcm)
        }
        decoder = dec
        try {
            if (!ScrcpyMux.readMagic(input)) {
                RuntimeLog.w("Uplink", "bad SCP2 magic")
                return
            }
            dec.start()
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val frame = ScrcpyMux.readFrame(input) ?: break
                when (frame.first) {
                    ScrcpyMux.TYPE_STREAM -> dec.feed(frame.second)
                    ScrcpyMux.TYPE_CTRL -> handleCtrl(frame.second, sink)
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            if (running.get()) RuntimeLog.w("Uplink", "client ended: ${e.message}")
        } finally {
            eventServer.setMicMuxSink(null)
            runCatching { dec.stop() }
            if (decoder === dec) decoder = null
            runCatching { socket.close() }
            synchronized(clientLock) {
                if (clientSocket === socket) clientSocket = null
            }
            source?.setConnected(false)
        }
    }

    private fun handleCtrl(payload: ByteArray, sink: MuxDownlinkSinkAdapter) {
        val json = String(payload, StandardCharsets.UTF_8)
        val event = DeviceEvent.fromJson(json)
        if (event?.type == DeviceEvent.TYPE_STATUS && event.action == DeviceEvent.ACTION_GET) {
            sink.writeStatus(eventServer.micStatusSnapshotBytes())
        }
    }

    private fun closeClient(replacing: Boolean) {
        val sock: LocalSocket?
        val thread: Thread?
        val dec: OpusUplinkDecoder?
        synchronized(clientLock) {
            sock = clientSocket
            clientSocket = null
            thread = clientThread
            clientThread = null
            dec = decoder
            decoder = null
        }
        eventServer.setMicMuxSink(null)
        runCatching { sock?.close() }
        thread?.interrupt()
        runCatching { dec?.stop() }
        if (!replacing && sock != null) source?.setConnected(false)
    }

    private fun cleanupSockets() {
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

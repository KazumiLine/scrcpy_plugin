package io.mo.scrcpy_plugin.audio.scrcpy

import android.net.LocalServerSocket
import android.net.LocalSocket
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.ScrcpyMux
import io.mo.scrcpy_plugin.core.model.DeviceEvent
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.event.EventDownlinkServer
import io.mo.scrcpy_plugin.event.MuxDownlinkSinkAdapter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Mic uplink + mic events on one socket (SCP2 mux).
 *
 * PC → device: TYPE_STREAM = Opus; TYPE_CTRL = JSON status.get
 * Device → PC: TYPE_EVENT / TYPE_STATUS = JSON
 */
class ScrcpyUplinkServer(
    private val eventServer: EventDownlinkServer
) {

    private val running = AtomicBoolean(false)
    private val clientLock = Any()
    @Volatile private var serverSocket: LocalServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientThread: Thread? = null
    @Volatile private var clientSocket: LocalSocket? = null
    @Volatile private var decoder: OpusUplinkDecoder? = null
    @Volatile private var source: ScrcpyUplinkSource? = null
    @Volatile private var onLive: (() -> Unit)? = null
    @Volatile private var onIdle: (() -> Unit)? = null
    @Volatile private var muxSink: MuxDownlinkSinkAdapter? = null

    val isRunning: Boolean get() = running.get()

    fun start(
        target: ScrcpyUplinkSource,
        onLiveUplink: (() -> Unit)? = null,
        onUplinkIdle: (() -> Unit)? = null
    ) {
        onLive = onLiveUplink
        onIdle = onUplinkIdle
        if (!running.compareAndSet(false, true)) {
            source = target
            return
        }
        source = target
        acceptThread = thread(name = "scrcpy-uplink-accept", isDaemon = true) {
            try {
                val server = LocalServerSocket(Constants.SCRCPY_UPLINK_SOCKET)
                serverSocket = server
                PluginLog.b("ScrcpyUplink") {
                    "listening on localabstract:${Constants.SCRCPY_UPLINK_SOCKET} (SCP2 mux)"
                }
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) {
                            PluginLog.b("ScrcpyUplink") { "accept failed: ${e.message}" }
                        }
                        break
                    }
                    PluginLog.b("ScrcpyUplink") { "client connected" }
                    closeClient(replacing = true)
                    synchronized(clientLock) {
                        clientSocket = client
                    }
                    source?.setConnected(true)
                    onLive?.invoke()
                    clientThread = thread(name = "scrcpy-uplink-client", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                PluginLog.b("ScrcpyUplink") { "server error: ${e.message}" }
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
        PluginLog.b("ScrcpyUplink") { "stopping uplink server" }
        closeClient(replacing = false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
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
                    PluginLog.b("ScrcpyUplink") { "mux write failed: ${t.message}" }
                    false
                }
            }
        )
        muxSink = sink
        eventServer.setMicMuxSink(sink)
        sink.writeStatus(eventServer.micStatusSnapshotBytes())

        val dec = OpusUplinkDecoder { monoPcm ->
            if (monoPcm.isNotEmpty()) {
                source?.offerPcm(monoPcm)
            }
        }
        decoder = dec
        try {
            if (!ScrcpyMux.readMagic(input)) {
                PluginLog.b("ScrcpyUplink") { "bad SCP2 magic, closing" }
                return
            }
            dec.start()
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val frame = ScrcpyMux.readFrame(input) ?: break
                when (frame.first) {
                    ScrcpyMux.TYPE_STREAM -> dec.feed(frame.second)
                    ScrcpyMux.TYPE_CTRL -> handleCtrl(frame.second, sink)
                    else -> PluginLog.b("ScrcpyUplink") {
                        "ignored mux type=${frame.first}"
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                PluginLog.b("ScrcpyUplink") { "client stream ended: ${e.message}" }
            }
        } finally {
            eventServer.setMicMuxSink(null)
            muxSink = null
            runCatching { dec.stop() }
            if (decoder === dec) decoder = null
            runCatching { socket.close() }
            var becameIdle = false
            synchronized(clientLock) {
                if (clientSocket === socket) {
                    clientSocket = null
                    becameIdle = true
                }
            }
            if (becameIdle) {
                source?.setConnected(false)
                onIdle?.invoke()
            }
            PluginLog.b("ScrcpyUplink") { "client disconnected" }
        }
    }

    private fun handleCtrl(payload: ByteArray, sink: MuxDownlinkSinkAdapter) {
        val json = String(payload, StandardCharsets.UTF_8)
        val event = DeviceEvent.fromJson(json)
        if (event?.type == DeviceEvent.TYPE_STATUS &&
            event.action == DeviceEvent.ACTION_GET
        ) {
            PluginLog.b("ScrcpyUplink") { "status get (mic mux)" }
            sink.writeStatus(eventServer.micStatusSnapshotBytes())
        } else {
            PluginLog.b("ScrcpyUplink") { "ignored ctrl: $json" }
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
        muxSink = null
        runCatching { sock?.close() }
        thread?.interrupt()
        runCatching { dec?.stop() }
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

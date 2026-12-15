package io.mo.scrcpy_plugin.audio

import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.Constants
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Accepts hooked-process PCM clients on TCP loopback.
 *
 * ContentProvider openFile fails on modern Android when Xposed uses the system
 * ContextResolver ("calling package android does not match caller's uid").
 * Same fix as [io.mo.scrcpy_plugin.video.VideoFanoutServer].
 *
 * Wire (per connection):
 *   client → [u32 BE sampleRate][u32 BE channels]
 *   server → raw PCM16 LE stream (converted to requested rate/channels)
 */
class PcmFanoutServer(private val publisher: SharedPcmPublisher) {

    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = thread(name = "scrcpy-pcm-fanout", isDaemon = true) {
            try {
                val server = ServerSocket(
                    Constants.SCRCPY_PCM_FANOUT_TCP_PORT,
                    8,
                    InetAddress.getByName("127.0.0.1")
                )
                serverSocket = server
                PluginLog.b("PcmFanout") {
                    "listening on 127.0.0.1:${Constants.SCRCPY_PCM_FANOUT_TCP_PORT}"
                }
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) {
                            PluginLog.b("PcmFanout") { "accept failed: ${e.message}" }
                        }
                        break
                    }
                    thread(name = "scrcpy-pcm-client-${client.port}", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                PluginLog.b("PcmFanout") { "server error: ${e.message}" }
            } finally {
                running.set(false)
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.tcpNoDelay = true
            client.soTimeout = 5_000
            val input = DataInputStream(client.getInputStream())
            val sampleRate = input.readInt().coerceIn(8_000, 192_000)
            val channels = input.readInt().coerceIn(1, 8)
            client.soTimeout = 0
            PluginLog.b("PcmFanout") {
                "client ${client.port} sr=$sampleRate ch=$channels"
            }
            publisher.attachConsumer(
                consumerPackage = "tcp-${client.port}",
                sampleRate = sampleRate,
                channels = channels,
                output = client.getOutputStream(),
                closeable = client
            )
        } catch (t: Throwable) {
            PluginLog.b("PcmFanout") { "client setup failed: ${t.message}" }
            runCatching { client.close() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        PluginLog.b("PcmFanout") { "stopping" }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }
}

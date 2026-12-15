package io.mo.scrcpy_plugin.video

import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.Constants
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Accepts hooked-process clients on TCP loopback and attaches them to
 * [SharedVideoPublisher].
 *
 * Abstract LocalSocket is blocked by SELinux MLS between different app UIDs;
 * ContentProviders are often invisible to product/system Camera apps. Loopback
 * TCP avoids both.
 */
class VideoFanoutServer(private val publisher: SharedVideoPublisher) {

    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = thread(name = "scrcpy-video-fanout", isDaemon = true) {
            try {
                val server = ServerSocket(
                    Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT,
                    8,
                    InetAddress.getByName("127.0.0.1")
                )
                serverSocket = server
                PluginLog.b("VideoFanout") {
                    "listening on 127.0.0.1:${Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT}"
                }
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) {
                            PluginLog.b("VideoFanout") { "accept failed: ${e.message}" }
                        }
                        break
                    }
                    PluginLog.b("VideoFanout") {
                        "client connected ${client.inetAddress}:${client.port}"
                    }
                    try {
                        client.tcpNoDelay = true
                        publisher.attachConsumer(
                            "tcp-${client.port}",
                            client.getOutputStream(),
                            client
                        )
                    } catch (t: Throwable) {
                        PluginLog.b("VideoFanout") { "attach failed: ${t.message}" }
                        runCatching { client.close() }
                    }
                }
            } catch (e: Exception) {
                PluginLog.b("VideoFanout") { "server error: ${e.message}" }
            } finally {
                running.set(false)
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        PluginLog.b("VideoFanout") { "stopping" }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }
}

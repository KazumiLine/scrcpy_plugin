package io.mo.scrcpy_plugin.runtime.video

import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class VideoFanoutServer(private val source: ScrcpyVideoUplinkSource) {

    private data class Client(val id: String, val out: DataOutputStream, val socket: Socket)

    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var serverSocket: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "runtime-video-fanout", isDaemon = true) {
            try {
                val server = ServerSocket(
                    Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT,
                    8,
                    InetAddress.getByName("127.0.0.1")
                )
                serverSocket = server
                RuntimeLog.i("VideoFanout", "listening 127.0.0.1:${Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT}")
                while (running.get()) {
                    val sock = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) RuntimeLog.w("VideoFanout", "accept: ${e.message}")
                        break
                    }
                    sock.tcpNoDelay = true
                    val client = Client("tcp-${sock.port}", DataOutputStream(sock.getOutputStream()), sock)
                    clients.add(client)
                    bootstrapClient(client)
                    thread(name = "runtime-vfanout-${sock.port}", isDaemon = true) {
                        runCatching {
                            val buf = ByteArray(1)
                            while (running.get() && sock.getInputStream().read(buf) >= 0) { }
                        }
                        clients.remove(client)
                        runCatching { sock.close() }
                    }
                }
            } catch (e: Exception) {
                RuntimeLog.e("VideoFanout", "server error: ${e.message}", e)
            } finally {
                running.set(false)
                runCatching { serverSocket?.close() }
            }
        }
    }

    fun onPacket(frame: ScrcpyVideoFrame.Media) {
        val wire = frame.toWireBytes()
        clients.forEach { c ->
            runCatching {
                c.out.write(wire)
                c.out.flush()
            }.onFailure {
                clients.remove(c)
                runCatching { c.socket.close() }
            }
        }
    }

    private fun bootstrapClient(client: Client) {
        val boot = source.snapshotForConsumer() ?: return
        runCatching {
            client.out.write(boot.meta.toBytes())
            client.out.flush()
            boot.configPayload?.let { cfg ->
                val config = ScrcpyVideoFrame.Media(true, false, 0L, cfg)
                client.out.write(config.toWireBytes())
                client.out.flush()
            }
            val keyIdx = boot.recent.indexOfLast { it.isKeyFrame && !it.isConfig }
            if (keyIdx >= 0) {
                val end = minOf(boot.recent.size, keyIdx + 4)
                for (i in keyIdx until end) {
                    val f = boot.recent[i]
                    if (f.isConfig) continue
                    client.out.write(f.toWireBytes())
                    client.out.flush()
                }
            }
            RuntimeLog.i("VideoFanout", "bootstrapped ${client.id}")
        }.onFailure {
            clients.remove(client)
            runCatching { client.socket.close() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        clients.forEach { runCatching { it.socket.close() } }
        clients.clear()
        runCatching { serverSocket?.close() }
    }
}

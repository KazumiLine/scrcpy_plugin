package io.mo.scrcpy_plugin.runtime.audio

import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.runtime.RuntimeLog
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class PcmFanoutServer(private val source: ScrcpyUplinkSource) {

    private data class Consumer(
        val id: String,
        val out: OutputStream,
        val sampleRate: Int,
        val channels: Int,
        val closeable: Closeable?
    )

    private val running = AtomicBoolean(false)
    private val consumers = ConcurrentHashMap<String, Consumer>()
    private val consumerSeq = AtomicLong(0L)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var writerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        writerThread = thread(name = "runtime-pcm-writer", isDaemon = true) {
            val frame = ByteArray(4096)
            while (running.get()) {
                if (consumers.isEmpty()) {
                    Thread.sleep(50)
                    continue
                }
                val n = source.readPcm16(frame, frame.size)
                if (n <= 0) continue
                val chunk = frame.copyOf(n)
                consumers.values.forEach { c ->
                    runCatching { c.out.write(chunk); c.out.flush() }
                }
            }
        }
        acceptThread = thread(name = "runtime-pcm-fanout", isDaemon = true) {
            try {
                val server = ServerSocket(
                    Constants.SCRCPY_PCM_FANOUT_TCP_PORT,
                    8,
                    InetAddress.getByName("127.0.0.1")
                )
                serverSocket = server
                RuntimeLog.i("PcmFanout", "listening on 127.0.0.1:${Constants.SCRCPY_PCM_FANOUT_TCP_PORT}")
                while (running.get()) {
                    val client = try {
                        server.accept()
                    } catch (e: IOException) {
                        if (running.get()) RuntimeLog.w("PcmFanout", "accept failed: ${e.message}")
                        break
                    }
                    thread(name = "runtime-pcm-client-${client.port}", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                RuntimeLog.e("PcmFanout", "server error: ${e.message}", e)
            } finally {
                running.set(false)
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }
    }

    private fun handleClient(client: Socket) {
        val id = "tcp-${client.port}-${consumerSeq.incrementAndGet()}"
        try {
            client.tcpNoDelay = true
            client.soTimeout = 5_000
            val input = DataInputStream(client.getInputStream())
            val sampleRate = input.readInt().coerceIn(8_000, 192_000)
            val channels = input.readInt().coerceIn(1, 8)
            client.soTimeout = 0
            val consumer = Consumer(
                id = id,
                out = client.getOutputStream(),
                sampleRate = sampleRate,
                channels = channels,
                closeable = client
            )
            consumers[id] = consumer
            RuntimeLog.i("PcmFanout", "client $id sr=$sampleRate ch=$channels")
            while (running.get() && !client.isClosed) {
                Thread.sleep(500)
            }
        } catch (t: Throwable) {
            RuntimeLog.w("PcmFanout", "client $id ended: ${t.message}")
        } finally {
            consumers.remove(id)
            runCatching { client.close() }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        writerThread?.interrupt()
        consumers.clear()
    }
}

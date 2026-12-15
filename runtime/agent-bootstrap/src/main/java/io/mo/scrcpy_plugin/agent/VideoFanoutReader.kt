package io.mo.scrcpy_plugin.agent

import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

class VideoFanoutReader : Closeable {
    private data class OpenStream(
        val input: DataInputStream,
        val closeables: List<Closeable>
    )

    private val streamRef = AtomicReference<OpenStream?>()
    @Volatile var meta: ScrcpyVideoCodecMeta? = null
        private set

    fun ensureOpen(): Boolean {
        if (streamRef.get() != null) return true
        val open = runCatching {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.soTimeout = 5000
            sock.connect(InetSocketAddress("127.0.0.1", Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT), 1500)
            OpenStream(DataInputStream(sock.getInputStream()), listOf(sock))
        }.getOrNull() ?: return false
        if (!streamRef.compareAndSet(null, open)) {
            open.closeables.forEach { runCatching { it.close() } }
            return streamRef.get() != null
        }
        return try {
            val metaBuf = ByteArray(12)
            readFully(open.input, metaBuf)
            val parsed = ScrcpyVideoCodecMeta.parse(metaBuf) ?: run {
                close()
                return false
            }
            meta = parsed
            true
        } catch (_: Throwable) {
            close()
            false
        }
    }

    fun readFrame(): ScrcpyVideoFrame.Media? {
        if (!ensureOpen()) return null
        val input = streamRef.get()?.input ?: return null
        return try {
            val header = ByteArray(ScrcpyVideoFrame.HEADER_SIZE)
            if (!readFully(input, header)) return null
            when (val parsed = ScrcpyVideoFrame.parseHeaderAndSize(header)) {
                is ScrcpyVideoFrame.ParsedHeader.Session -> null
                is ScrcpyVideoFrame.ParsedHeader.Media -> {
                    val payload = ByteArray(parsed.size)
                    if (!readFully(input, payload)) {
                        close()
                        return null
                    }
                    ScrcpyVideoFrame.Media(parsed.isConfig, parsed.isKeyFrame, parsed.pts, payload)
                }
                null -> null
            }
        } catch (_: Throwable) {
            close()
            null
        }
    }

    override fun close() {
        streamRef.getAndSet(null)?.closeables?.forEach { runCatching { it.close() } }
    }

    private fun readFully(input: DataInputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }
}

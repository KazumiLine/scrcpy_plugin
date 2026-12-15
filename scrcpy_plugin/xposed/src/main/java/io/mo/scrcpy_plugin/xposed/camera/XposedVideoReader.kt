package io.mo.scrcpy_plugin.xposed.camera

import android.content.Context
import android.net.Uri
import android.util.Log
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.xposed.MicInjectGate
import java.io.Closeable
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads scrcpy-framed video packets in the hooked process.
 *
 * Prefers TCP loopback fan-out (works for system Camera despite package
 * visibility / SELinux MLS). Falls back to [VideoStreamProvider] pipe.
 *
 * Stream layout:
 *   [12-byte codec meta once]
 *   repeating [12-byte frame header][payload]
 *
 * Socket SO_TIMEOUT prevents forever-blocking when uplink/placeholder is down.
 */
class XposedVideoReader(private val context: Context) {

    private data class OpenStream(
        val input: DataInputStream,
        val closeables: List<Closeable>
    )

    private val streamRef = AtomicReference<OpenStream?>()
    @Volatile var meta: ScrcpyVideoCodecMeta? = null
        private set

    fun ensureOpen(): Boolean {
        if (streamRef.get() != null) return true
        val open = openViaFanout() ?: openViaProvider() ?: return false
        if (!streamRef.compareAndSet(null, open)) {
            open.closeables.forEach { runCatching { it.close() } }
            return streamRef.get() != null
        }
        return try {
            val metaBuf = ByteArray(12)
            if (!readFully(open.input, metaBuf, META_READ_TIMEOUT_MS)) {
                Log.w(TAG, "codec meta read timed out")
                close()
                return false
            }
            val parsed = ScrcpyVideoCodecMeta.parse(metaBuf)
            if (parsed == null) {
                Log.w(TAG, "invalid codec meta")
                close()
                false
            } else {
                meta = parsed
                Log.i(TAG, "video stream open codec=${parsed.codec} ${parsed.width}x${parsed.height}")
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "open video stream failed: ${t.message}")
            close()
            false
        }
    }

    private fun openViaFanout(): OpenStream? {
        if (!MicInjectGate.canUseTcpFanout(context)) return null
        return runCatching {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.soTimeout = FRAME_READ_TIMEOUT_MS
            sock.connect(
                InetSocketAddress("127.0.0.1", Constants.SCRCPY_VIDEO_FANOUT_TCP_PORT),
                CONNECT_TIMEOUT_MS
            )
            OpenStream(DataInputStream(sock.getInputStream()), listOf(sock))
        }.onFailure {
            Log.w(TAG, "fanout connect failed: ${it.message}")
        }.getOrNull()
    }

    private fun openViaProvider(): OpenStream? {
        val uri = Uri.parse("content://${Constants.PROVIDER_VIDEO}/stream")
        val pfd = runCatching {
            io.mo.scrcpy_plugin.xposed.ProviderAccess.contentResolver(context)
                .openFileDescriptor(uri, "r")
        }.getOrNull() ?: return null
        val fis = FileInputStream(pfd.fileDescriptor)
        return OpenStream(DataInputStream(fis), listOf(fis, pfd))
    }

    fun readFrame(): ScrcpyVideoFrame.Media? {
        if (!ensureOpen()) return null
        val input = streamRef.get()?.input ?: return null
        try {
            while (true) {
                val headerBuf = ByteArray(ScrcpyVideoFrame.HEADER_SIZE)
                if (!readFully(input, headerBuf, FRAME_READ_TIMEOUT_MS)) {
                    // Idle gap (no packet yet) — caller should retry without tearing down.
                    return null
                }
                when (val parsed = ScrcpyVideoFrame.parseHeaderAndSize(headerBuf)) {
                    is ScrcpyVideoFrame.ParsedHeader.Session -> {
                        val m = meta
                        if (m != null) {
                            meta = m.copy(width = parsed.width, height = parsed.height)
                        }
                    }
                    is ScrcpyVideoFrame.ParsedHeader.Media -> {
                        val payload = ByteArray(parsed.size)
                        if (!readFully(input, payload, FRAME_READ_TIMEOUT_MS)) {
                            close()
                            return null
                        }
                        return ScrcpyVideoFrame.Media(
                            isConfig = parsed.isConfig,
                            isKeyFrame = parsed.isKeyFrame,
                            pts = parsed.pts,
                            payload = payload
                        )
                    }
                    null -> {
                        close()
                        return null
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            return null
        } catch (_: InterruptedIOException) {
            return null
        } catch (_: Throwable) {
            close()
            return null
        }
    }

    fun close() {
        streamRef.getAndSet(null)?.let { open ->
            runCatching { open.input.close() }
            open.closeables.forEach { runCatching { it.close() } }
        }
        meta = null
    }

    /**
     * @return false on timeout (partial/no data); throws on hard EOF/IO errors.
     */
    private fun readFully(input: DataInputStream, buf: ByteArray, timeoutMs: Int): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var off = 0
        while (off < buf.size) {
            if (System.currentTimeMillis() > deadline) return false
            val n = try {
                input.read(buf, off, buf.size - off)
            } catch (_: SocketTimeoutException) {
                if (off == 0) return false
                // Partial header already read — keep waiting until deadline.
                continue
            }
            if (n < 0) throw IOException("EOF")
            off += n
        }
        return true
    }

    private companion object {
        const val TAG = "ScrcpyPlugin-VRead"
        const val CONNECT_TIMEOUT_MS = 1_500
        const val META_READ_TIMEOUT_MS = 2_000
        const val FRAME_READ_TIMEOUT_MS = 1_500
    }
}

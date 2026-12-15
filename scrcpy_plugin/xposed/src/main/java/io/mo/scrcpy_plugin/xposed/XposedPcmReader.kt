package io.mo.scrcpy_plugin.xposed

import android.content.Context
import android.net.Uri
import io.mo.scrcpy_plugin.core.Constants
import java.io.Closeable
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 在目标 App 进程内读取注入 PCM。
 *
 * Prefer TCP fanout ([Constants.SCRCPY_PCM_FANOUT_TCP_PORT]) — ContentProvider
 * open via system Context fails on API 31+ with uid/package mismatch.
 * Falls back to [Constants.PROVIDER_PCM] when fanout is unavailable.
 *
 * Reads use a short SO_TIMEOUT so [release] (from AudioRecord.stop) can unblock
 * a record thread waiting on the fanout socket — required for Telegram voice
 * preview finalization when the app only stop()s and never release()s.
 */
class XposedPcmReader(
    private val context: Context,
    private val sampleRate: Int,
    private val channels: Int
) {

    private data class OpenStream(
        val input: InputStream,
        val closeables: List<Closeable>
    )

    private val streamRef = AtomicReference<OpenStream?>()
    private val closed = AtomicBoolean(false)
    private val tempBuf = ByteArray(4096)

    fun read(out: ByteBuffer, size: Int): Int {
        if (closed.get()) return -1
        val stream = ensureStream()?.input ?: return -1
        var totalWritten = 0
        var remaining = size
        try {
            while (remaining > 0) {
                if (closed.get()) {
                    return if (totalWritten > 0) totalWritten else -1
                }
                val want = minOf(remaining, tempBuf.size)
                val n = try {
                    stream.read(tempBuf, 0, want)
                } catch (_: SocketTimeoutException) {
                    if (closed.get()) return if (totalWritten > 0) totalWritten else -1
                    if (totalWritten > 0) break
                    continue
                }
                if (n < 0) {
                    return if (totalWritten > 0) totalWritten else -1
                }
                if (n == 0) break
                out.put(tempBuf, 0, n)
                totalWritten += n
                remaining -= n
            }
        } catch (_: Throwable) {
            closeStream()
            return -1
        }
        return totalWritten
    }

    fun read(out: ByteArray, offset: Int, size: Int): Int {
        if (closed.get()) return -1
        val stream = ensureStream()?.input ?: return -1
        return try {
            var totalRead = 0
            while (totalRead < size) {
                if (closed.get()) {
                    return if (totalRead > 0) totalRead else -1
                }
                val n = try {
                    stream.read(out, offset + totalRead, size - totalRead)
                } catch (_: SocketTimeoutException) {
                    if (closed.get()) return if (totalRead > 0) totalRead else -1
                    if (totalRead > 0) break
                    continue
                }
                if (n < 0) {
                    return if (totalRead > 0) totalRead else -1
                }
                if (n == 0) break
                totalRead += n
            }
            totalRead
        } catch (_: Throwable) {
            closeStream()
            -1
        }
    }

    fun readFloatBytes(out: ByteArray, offset: Int, size: Int): Int {
        val sampleCount = size / 4
        if (sampleCount <= 0) return 0

        val pcm16 = ByteArray(sampleCount * 2)
        val n = read(pcm16, 0, pcm16.size)
        if (n < 0) return -1

        val src = ByteBuffer.wrap(pcm16, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val dst = ByteBuffer.wrap(out, offset, size).order(ByteOrder.LITTLE_ENDIAN)
        val floats = n / 2
        repeat(floats) {
            dst.putFloat(src.get(it) / 32768f)
        }
        return floats * 4
    }

    fun readFloatBuffer(out: ByteBuffer, size: Int): Int {
        val sampleCount = size / 4
        if (sampleCount <= 0) return 0

        val pcm16 = ByteArray(sampleCount * 2)
        val n = read(pcm16, 0, pcm16.size)
        if (n < 0) return -1

        val src = ByteBuffer.wrap(pcm16, 0, n).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        out.order(ByteOrder.LITTLE_ENDIAN)
        val floats = n / 2
        repeat(floats) {
            out.putFloat(src.get(it) / 32768f)
        }
        return floats * 4
    }

    private fun ensureStream(): OpenStream? {
        if (closed.get()) return null
        streamRef.get()?.let { return it }
        val open = openViaFanout() ?: openViaProvider() ?: return null
        if (closed.get()) {
            open.closeables.forEach { runCatching { it.close() } }
            return null
        }
        if (streamRef.compareAndSet(null, open)) return open
        open.closeables.forEach { runCatching { it.close() } }
        return streamRef.get()
    }

    private fun openViaFanout(): OpenStream? {
        if (!MicInjectGate.canUseTcpFanout(context)) return null
        return runCatching {
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.soTimeout = READ_TIMEOUT_MS
            sock.connect(
                InetSocketAddress("127.0.0.1", Constants.SCRCPY_PCM_FANOUT_TCP_PORT),
                1_500
            )
            DataOutputStream(sock.getOutputStream()).apply {
                writeInt(sampleRate)
                writeInt(channels)
                flush()
            }
            OpenStream(sock.getInputStream(), listOf(sock))
        }.getOrNull()
    }

    private fun openViaProvider(): OpenStream? {
        val uri = Uri.parse(
            "content://${Constants.PROVIDER_PCM}/stream?sr=$sampleRate&ch=$channels"
        )
        val pfd = ProviderAccess.openPcmDescriptor(context, uri) ?: return null
        return OpenStream(FileInputStream(pfd.fileDescriptor), listOf(pfd))
    }

    fun release() {
        closed.set(true)
        closeStream()
    }

    private fun closeStream() {
        streamRef.getAndSet(null)?.closeables?.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val READ_TIMEOUT_MS = 200
    }
}

package io.mo.scrcpy_plugin.runtime.audio

import io.mo.scrcpy_plugin.core.audio.ComfortNoise
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class ScrcpyUplinkSource(
    private val ringCapacityBytes: Int = DEFAULT_RING_BYTES
) {
    private val lock = ReentrantLock()
    private val ring = ByteArray(ringCapacityBytes)
    private var readPos = 0
    private var writePos = 0
    private var available = 0
    @Volatile private var connected = false
    @Volatile private var totalOffered = 0L

    fun setConnected(value: Boolean) {
        connected = value
    }

    fun offerPcm(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0) return
        lock.withLock {
            var off = offset
            var remaining = length
            while (remaining > 0) {
                if (available == ring.size) {
                    val drop = minOf(remaining, 960 * BYTES_PER_FRAME)
                    readPos = (readPos + drop) % ring.size
                    available -= drop
                }
                val space = ring.size - available
                val chunk = minOf(remaining, space, ring.size - writePos)
                System.arraycopy(data, off, ring, writePos, chunk)
                writePos = (writePos + chunk) % ring.size
                available += chunk
                off += chunk
                remaining -= chunk
            }
            totalOffered += length
        }
    }

    fun readPcm16(out: ByteArray, maxBytes: Int): Int {
        val want = maxBytes - (maxBytes % BYTES_PER_FRAME)
        if (want <= 0) return 0
        val got = lock.withLock {
            val n = minOf(want, available)
            if (n <= 0) return@withLock 0
            val aligned = n - (n % BYTES_PER_FRAME)
            if (aligned <= 0) return@withLock 0
            var written = 0
            while (written < aligned) {
                val chunk = minOf(aligned - written, ring.size - readPos)
                System.arraycopy(ring, readPos, out, written, chunk)
                readPos = (readPos + chunk) % ring.size
                written += chunk
            }
            available -= aligned
            aligned
        }
        if (got > 0) return got
        if (!connected) {
            out.fill(0, 0, want)
            return want
        }
        val buf = java.nio.ByteBuffer.wrap(out, 0, want)
        ComfortNoise.putPcm16(buf, want)
        return want
    }

    fun totalOfferedBytes(): Long = totalOffered

    fun release() {
        lock.withLock {
            readPos = 0
            writePos = 0
            available = 0
        }
        connected = false
    }

    private companion object {
        const val BYTES_PER_FRAME = 2
        const val DEFAULT_RING_BYTES = 48_000 * 2 * 3 / 10
    }
}

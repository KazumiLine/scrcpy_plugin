package io.mo.scrcpy_plugin.audio.scrcpy

import io.mo.scrcpy_plugin.audio.AudioSourceProvider
import io.mo.scrcpy_plugin.core.audio.ComfortNoise
import io.mo.scrcpy_plugin.core.model.SourceType
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 从 ring buffer 读取主时钟格式（48kHz 单声道 PCM16）的实时上行 PCM。
 *
 * - 有数据：写出并对齐到 2 字节帧
 * - 暂无数据：填充舒适噪声（保持虚拟麦存活，避免 VAD 判死）
 * - 永不返回 -1，避免 SharedPcmPublisher 触发 EOF 策略
 */
class ScrcpyUplinkSource(
    private val ringCapacityBytes: Int = DEFAULT_RING_BYTES
) : AudioSourceProvider {

    override val type = SourceType.STREAM

    private val lock = ReentrantLock()
    private val ring = ByteArray(ringCapacityBytes)
    private var readPos = 0
    private var writePos = 0
    private var available = 0
    private var startedAtMs = System.currentTimeMillis()
    @Volatile private var connected = false

    fun setConnected(value: Boolean) {
        connected = value
    }

    fun isConnected(): Boolean = connected

    /** 写入解码后的主时钟 PCM。满时丢弃最旧数据。 */
    fun offerPcm(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0) return
        lock.withLock {
            var off = offset
            var remaining = length
            while (remaining > 0) {
                if (available == ring.size) {
                    // 丢弃最旧一帧对齐块，腾出空间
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
        }
    }

    override suspend fun read(out: ByteBuffer, sampleRate: Int, channels: Int): Int {
        val want = out.remaining().let { it - (it % BYTES_PER_FRAME) }
        if (want <= 0) return 0

        val got = lock.withLock {
            val n = minOf(want, available)
            if (n <= 0) return@withLock 0
            val aligned = n - (n % BYTES_PER_FRAME)
            if (aligned <= 0) return@withLock 0
            var written = 0
            while (written < aligned) {
                val chunk = minOf(aligned - written, ring.size - readPos)
                out.put(ring, readPos, chunk)
                readPos = (readPos + chunk) % ring.size
                written += chunk
            }
            available -= aligned
            aligned
        }

        if (got > 0) return got

        // No uplink PCM: only keep the pipe alive with comfort noise while connected.
        // When disconnected, write true silence so leftover fanout readers go quiet
        // (hooks should already switch to REAL_MIC via SourceResolver).
        if (!connected) {
            val zeros = ByteArray(want)
            out.put(zeros)
            return want
        }
        ComfortNoise.putPcm16(out, want)
        return want
    }

    override fun positionMs(): Long = System.currentTimeMillis() - startedAtMs
    override fun durationMs(): Long = 0L

    override fun reset() {
        lock.withLock {
            readPos = 0
            writePos = 0
            available = 0
            startedAtMs = System.currentTimeMillis()
        }
    }

    override fun release() {
        reset()
        connected = false
    }

    fun availableBytes(): Int = lock.withLock { available }

    private companion object {
        const val BYTES_PER_FRAME = 2
        // ~300ms @48k mono PCM16 — small enough for latency, large enough to avoid drop stutter
        const val DEFAULT_RING_BYTES = 48_000 * 2 * 3 / 10
    }
}

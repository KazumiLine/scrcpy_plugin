package io.mo.scrcpy_plugin.runtime.video

import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class ScrcpyVideoUplinkSource(private val maxPackets: Int = DEFAULT_MAX_PACKETS) {
    private val lock = ReentrantLock()
    private val packets = ArrayDeque<ScrcpyVideoFrame.Media>(maxPackets)
    private var waitConfig: ByteArray? = null
    @Volatile private var meta: ScrcpyVideoCodecMeta? = null
    @Volatile private var connected = false
    private var seq = 0L
    @Volatile private var totalPackets = 0L

    fun setConnected(value: Boolean) {
        connected = value
    }

    fun setMeta(newMeta: ScrcpyVideoCodecMeta) {
        meta = newMeta
    }

    fun getMeta(): ScrcpyVideoCodecMeta? = meta

    fun offerMedia(frame: ScrcpyVideoFrame.Media) {
        lock.withLock {
            if (frame.isConfig) waitConfig = frame.payload
            while (packets.size >= maxPackets) packets.removeFirst()
            packets.addLast(frame)
            seq++
            totalPackets++
        }
    }

    fun snapshotForConsumer(): ConsumerBootstrap? {
        val m = meta ?: return null
        return lock.withLock {
            ConsumerBootstrap(m, waitConfig, packets.toList(), seq)
        }
    }

    fun totalPackets(): Long = totalPackets

    fun release() {
        connected = false
        meta = null
        lock.withLock {
            packets.clear()
            waitConfig = null
            seq = 0L
        }
    }

    data class ConsumerBootstrap(
        val meta: ScrcpyVideoCodecMeta,
        val configPayload: ByteArray?,
        val recent: List<ScrcpyVideoFrame.Media>,
        val seq: Long
    )

    private companion object {
        const val DEFAULT_MAX_PACKETS = 8
    }
}

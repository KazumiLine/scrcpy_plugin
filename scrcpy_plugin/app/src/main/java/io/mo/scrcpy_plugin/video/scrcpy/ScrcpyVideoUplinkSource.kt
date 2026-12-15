package io.mo.scrcpy_plugin.video.scrcpy

import io.mo.scrcpy_plugin.core.model.ScrcpyVideoCodecMeta
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Ring of recent encoded video packets + codec meta for fan-out to hooked processes.
 */
class ScrcpyVideoUplinkSource(
    private val maxPackets: Int = DEFAULT_MAX_PACKETS
) {
    private val lock = ReentrantLock()
    private val packets = ArrayDeque<ScrcpyVideoFrame.Media>(maxPackets)
    private var waitConfig: ByteArray? = null

    @Volatile private var meta: ScrcpyVideoCodecMeta? = null
    @Volatile private var connected = false
    private var seq = 0L

    fun setConnected(value: Boolean) {
        connected = value
        // Do not clear the ring on disconnect: late joiners / placeholder handoff
        // still need the last config + keyframe. Live uplink replaces meta/packets
        // as new frames arrive.
    }

    fun clearPacketsKeepMeta() {
        lock.withLock {
            packets.clear()
            waitConfig = null
            seq = 0L
        }
    }

    fun isConnected(): Boolean = connected

    fun setMeta(newMeta: ScrcpyVideoCodecMeta) {
        meta = newMeta
    }

    fun getMeta(): ScrcpyVideoCodecMeta? = meta

    fun offerSession(width: Int, height: Int) {
        val current = meta ?: return
        meta = current.copy(width = width, height = height)
    }

    fun offerMedia(frame: ScrcpyVideoFrame.Media) {
        lock.withLock {
            if (frame.isConfig) {
                waitConfig = frame.payload
            }
            while (packets.size >= maxPackets) {
                packets.removeFirst()
            }
            packets.addLast(frame)
            seq++
        }
    }

    /**
     * Snapshot for a new consumer: codec meta + latest config + recent keyframe-aligned packets.
     */
    fun snapshotForConsumer(): ConsumerBootstrap? {
        val m = meta ?: return null
        return lock.withLock {
            val config = waitConfig
            val list = packets.toList()
            ConsumerBootstrap(m, config, list, seq)
        }
    }

    /**
     * Drain packets newer than [afterSeq]. Returns (packets, newSeq).
     */
    fun drainSince(afterSeq: Long): Pair<List<ScrcpyVideoFrame.Media>, Long> {
        return lock.withLock {
            // We don't track per-packet seq; return all current packets if seq advanced.
            if (seq <= afterSeq) return@withLock emptyList<ScrcpyVideoFrame.Media>() to seq
            packets.toList() to seq
        }
    }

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
        const val DEFAULT_MAX_PACKETS = 8 // ~0.27s @ 30fps (live ring; was 24/~0.8s)
    }
}

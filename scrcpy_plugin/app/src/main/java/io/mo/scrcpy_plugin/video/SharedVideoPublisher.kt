package io.mo.scrcpy_plugin.video

import android.os.ParcelFileDescriptor
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.core.model.ScrcpyVideoFrame
import io.mo.scrcpy_plugin.video.scrcpy.ScrcpyVideoUplinkSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Fan-out encoded scrcpy video packets to hooked processes.
 *
 * Wire format per consumer stream:
 *   [12-byte codec meta once]
 *   then repeating [12-byte frame header][payload]
 *
 * While PC uplink is absent, a [BlackPlaceholderFeed] keeps meta+black frames
 * flowing so hooked camera apps do not block forever on the first read.
 */
class SharedVideoPublisher {

    private data class Consumer(
        val id: String,
        val pkg: String,
        val out: DataOutputStream,
        val queue: Channel<ByteArray>,
        val closeable: Closeable?,
        val metaSent: AtomicBoolean = AtomicBoolean(false)
    )

    private val consumers = ConcurrentHashMap<String, Consumer>()
    private val consumerSeq = AtomicLong(0L)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var source: ScrcpyVideoUplinkSource? = null
    private val liveUplink = AtomicBoolean(false)
    @Volatile private var placeholder: BlackPlaceholderFeed? = null

    fun setSource(src: ScrcpyVideoUplinkSource?) {
        source = src
        if (src != null && !liveUplink.get()) {
            ensurePlaceholder()
        }
    }

    /** Real PC client is streaming — stop black placeholder. */
    fun markLiveUplink() {
        if (liveUplink.compareAndSet(false, true)) {
            stopPlaceholder()
            // Drop black placeholder packets; live client will send fresh config/IDR.
            source?.clearPacketsKeepMeta()
            PluginLog.b("VideoPub") { "live uplink active, placeholder stopped" }
        }
    }

    /** PC client disconnected — resume black frames so open cameras stay alive. */
    fun markUplinkIdle() {
        liveUplink.set(false)
        ensurePlaceholder()
        PluginLog.b("VideoPub") { "uplink idle, placeholder resumed" }
    }

    fun attachConsumer(consumerPackage: String, writeFd: ParcelFileDescriptor) {
        attachConsumer(
            consumerPackage = consumerPackage,
            output = FileOutputStream(writeFd.fileDescriptor),
            closeable = writeFd
        )
    }

    fun attachConsumer(consumerPackage: String, output: OutputStream, closeable: Closeable? = null) {
        if (!liveUplink.get()) ensurePlaceholder()
        val id = "${consumerPackage}-${android.os.Process.myPid()}-${consumerSeq.incrementAndGet()}"
        // Keep room for meta + config + keyframe bootstrap without DROP_OLDEST eating them.
        // Small live queue; bootstrap is capped to fit (meta+config+key+few).
        val queue = Channel<ByteArray>(capacity = 6, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val consumer = Consumer(
            id = id,
            pkg = consumerPackage,
            out = DataOutputStream(output),
            queue = queue,
            closeable = closeable
        )
        consumers[id] = consumer
        startConsumerWriter(consumer)
        // Retry bootstrap briefly — placeholder may still be configuring.
        var ok = ensureMetaThenBootstrap(consumer)
        if (!ok) {
            scope.launch {
                repeat(30) {
                    if (consumer.metaSent.get() || !consumers.containsKey(id)) return@launch
                    if (ensureMetaThenBootstrap(consumer)) return@launch
                    kotlinx.coroutines.delay(100)
                }
            }
        }
        PluginLog.b("VideoPub") { "consumer attached: $id metaSent=${consumer.metaSent.get()}" }
    }

    fun onStreamRestart() {
        val ids = consumers.keys.toList()
        if (ids.isEmpty()) return
        PluginLog.b("VideoPub") { "stream restart — detaching ${ids.size} fanout consumer(s)" }
        ids.forEach { detach(it) }
    }

    fun onPacket(frame: ScrcpyVideoFrame.Media) {
        consumers.values.forEach { c ->
            if (!c.metaSent.get()) {
                if (!ensureMetaThenBootstrap(c)) return@forEach
            }
            val wire = frame.toWireBytes()
            if (c.queue.trySend(wire).isFailure) detach(c.id)
        }
    }

    private fun ensurePlaceholder() {
        if (liveUplink.get()) return
        if (placeholder != null) return
        synchronized(this) {
            if (liveUplink.get() || placeholder != null) return
            val feed = BlackPlaceholderFeed(
                onMeta = { meta ->
                    source?.setMeta(meta)
                    // Wake any consumers waiting for first meta.
                    consumers.values.forEach { ensureMetaThenBootstrap(it) }
                },
                onFrame = { frame ->
                    if (liveUplink.get()) return@BlackPlaceholderFeed
                    // Placeholder frames are not offered by the uplink server.
                    source?.offerMedia(frame)
                    onPacket(frame)
                }
            )
            placeholder = feed
            feed.start()
        }
    }

    private fun stopPlaceholder() {
        synchronized(this) {
            placeholder?.stop()
            placeholder = null
        }
    }

    private fun ensureMetaThenBootstrap(consumer: Consumer): Boolean {
        if (consumer.metaSent.get()) return true
        val boot = source?.snapshotForConsumer() ?: return false
        synchronized(consumer) {
            if (consumer.metaSent.get()) return true
            try {
                // Send meta first and flush path via queue head priority: send meta alone.
                if (!consumer.queue.trySend(boot.meta.toBytes()).isSuccess) {
                    detach(consumer.id)
                    return false
                }
                val recent = boot.recent
                val config = recent.lastOrNull { it.isConfig }
                    ?: boot.configPayload?.let {
                        ScrcpyVideoFrame.Media(
                            isConfig = true, isKeyFrame = false, pts = 0L, payload = it
                        )
                    }
                if (config != null) {
                    consumer.queue.trySend(config.toWireBytes())
                }
                val keyIdx = recent.indexOfLast { it.isKeyFrame && !it.isConfig }
                if (keyIdx >= 0) {
                    // Cap bootstrap frames so we don't overflow the queue.
                    val end = minOf(recent.size, keyIdx + 4)
                    for (i in keyIdx until end) {
                        val f = recent[i]
                        if (f.isConfig) continue
                        if (!consumer.queue.trySend(f.toWireBytes()).isSuccess) break
                    }
                }
                consumer.metaSent.set(true)
                PluginLog.b("VideoPub") {
                    "bootstrapped ${consumer.id} codec=${boot.meta.codec} ${boot.meta.width}x${boot.meta.height}"
                }
                return true
            } catch (t: Throwable) {
                PluginLog.b("VideoPub") { "bootstrap ${consumer.id} failed: ${t.message}" }
                detach(consumer.id)
                return false
            }
        }
    }

    private fun startConsumerWriter(consumer: Consumer) {
        scope.launch {
            try {
                for (data in consumer.queue) {
                    consumer.out.write(data)
                    consumer.out.flush()
                }
            } catch (t: Throwable) {
                PluginLog.b("VideoPub") { "consumer ${consumer.id} write failed: ${t.message}" }
            } finally {
                detach(consumer.id)
            }
        }
    }

    fun detach(id: String) {
        consumers.remove(id)?.let { c ->
            runCatching { c.queue.close() }
            runCatching { c.out.close() }
            runCatching { c.closeable?.close() }
        }
    }

    fun release() {
        stopPlaceholder()
        liveUplink.set(false)
        consumers.keys.toList().forEach { detach(it) }
        source = null
    }
}

package io.mo.scrcpy_plugin.audio

import android.os.ParcelFileDescriptor
import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.runtime.RuntimeStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class SharedPcmPublisher(
    private val runtime: RuntimeStateHolder
) {
    private data class Consumer(
        val id: String,
        val pkg: String,
        val out: OutputStream,
        val queue: Channel<ByteArray>,
        val converter: Pcm16Converter,
        val closeable: Closeable?
    )

    private val consumers = ConcurrentHashMap<String, Consumer>()
    private val consumerSeq = AtomicLong(0L)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var currentSource: AudioSourceProvider = ComfortNoiseSource
    @Volatile private var writerStarted = false

    fun attachConsumer(
        consumerPackage: String,
        sampleRate: Int,
        channels: Int,
        writeFd: ParcelFileDescriptor
    ) {
        attachConsumer(
            consumerPackage = consumerPackage,
            sampleRate = sampleRate,
            channels = channels,
            output = FileOutputStream(writeFd.fileDescriptor),
            closeable = writeFd
        )
    }

    fun attachConsumer(
        consumerPackage: String,
        sampleRate: Int,
        channels: Int,
        output: OutputStream,
        closeable: Closeable? = null
    ) {
        val id = "${consumerPackage}-${android.os.Process.myPid()}-${consumerSeq.incrementAndGet()}"
        val queue = Channel<ByteArray>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val consumer = Consumer(
            id = id,
            pkg = consumerPackage,
            out = output,
            queue = queue,
            converter = Pcm16Converter(
                sourceSampleRate = MASTER_SAMPLE_RATE,
                sourceChannels = MASTER_CHANNELS,
                targetSampleRate = sampleRate.coerceAtLeast(8_000),
                targetChannels = channels.coerceAtLeast(1)
            ),
            closeable = closeable
        )
        consumers[id] = consumer
        startConsumerWriter(consumer)
        PluginLog.b("Publisher") { "consumer attached: $id sr=$sampleRate ch=$channels" }
        ensureWriterRunning()
    }

    fun setSource(src: AudioSourceProvider) {
        currentSource.release()
        currentSource = src
        runtime.setSource(src.type)
        PluginLog.b("Publisher") { "source -> ${src.type}" }
    }

    private fun ensureWriterRunning() {
        if (writerStarted) return
        synchronized(this) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch {
            val frame = ByteBuffer.allocate(4096)
            var nextSendAt = System.currentTimeMillis()
            while (isActive) {
                if (consumers.isEmpty()) {
                    kotlinx.coroutines.delay(50)
                    nextSendAt = System.currentTimeMillis()
                    continue
                }
                frame.clear()
                val n = runCatching {
                    currentSource.read(frame, MASTER_SAMPLE_RATE, MASTER_CHANNELS)
                }.getOrDefault(0)
                if (n > 0) {
                    frame.flip()
                    val data = ByteArray(frame.remaining()).also { frame.get(it) }
                    broadcast(data)
                    val bytesPerSec = MASTER_SAMPLE_RATE.toLong() * MASTER_CHANNELS * 2
                    val frameMs = (data.size.toLong() * 1000L + bytesPerSec - 1) / bytesPerSec
                    nextSendAt += frameMs
                    val sleep = nextSendAt - System.currentTimeMillis()
                    if (sleep > 0) kotlinx.coroutines.delay(sleep)
                    else if (sleep < -200) nextSendAt = System.currentTimeMillis()
                } else {
                    kotlinx.coroutines.delay(5)
                }
            }
        }
    }

    private fun broadcast(data: ByteArray) {
        consumers.values.forEach { c ->
            val payload = c.converter.convert(data)
            if (payload.isEmpty()) return@forEach
            if (c.queue.trySend(payload).isFailure) detach(c.id)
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
                PluginLog.b("Publisher") { "consumer ${consumer.id} write failed: ${t.message}" }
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

    private companion object {
        const val MASTER_SAMPLE_RATE = 48_000
        const val MASTER_CHANNELS = 1
    }
}

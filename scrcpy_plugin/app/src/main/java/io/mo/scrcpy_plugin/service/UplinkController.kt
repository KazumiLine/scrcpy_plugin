package io.mo.scrcpy_plugin.service

import io.mo.scrcpy_plugin.PluginLog
import io.mo.scrcpy_plugin.audio.PcmFanoutServer
import io.mo.scrcpy_plugin.audio.SharedPcmPublisher
import io.mo.scrcpy_plugin.audio.TonePcmSource
import io.mo.scrcpy_plugin.audio.scrcpy.ScrcpyUplinkServer
import io.mo.scrcpy_plugin.audio.scrcpy.ScrcpyUplinkSource
import io.mo.scrcpy_plugin.runtime.RuntimeStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UplinkController(
    private val runtime: RuntimeStateHolder,
    private val publisher: SharedPcmPublisher,
    private val uplinkServer: ScrcpyUplinkServer
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val fanout = PcmFanoutServer(publisher)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var source: ScrcpyUplinkSource? = null

    fun startUplink() {
        if (!started.compareAndSet(false, true)) {
            // Already running: refresh source binding if needed.
            source?.let {
                uplinkServer.start(
                    target = it,
                    onLiveUplink = { runtime.setAudioUplinkLive(true) },
                    onUplinkIdle = { runtime.setAudioUplinkLive(false) }
                )
            }
            return
        }
        scope.launch {
            val src = ScrcpyUplinkSource()
            source = src
            uplinkServer.start(
                target = src,
                onLiveUplink = { runtime.setAudioUplinkLive(true) },
                onUplinkIdle = { runtime.setAudioUplinkLive(false) }
            )
            if (runtime.value.toneHz <= 0f) {
                publisher.setSource(src)
            }
            fanout.start()
            runtime.setEnabled(true)
        }
    }

    fun stopUplink() {
        if (!started.compareAndSet(true, false)) return
        uplinkServer.stop()
        fanout.stop()
        source?.release()
        source = null
        runtime.setAudioUplinkLive(false)
        runtime.setToneHz(0f)
        runtime.setEnabled(false)
    }

    /** Local sine injection for MicDetector / AudioRecord hook verification. */
    fun startTone(hz: Float) {
        val f = hz.coerceIn(20f, 12_000f)
        // Set toneHz before startUplink() so the async coroutine does not
        // overwrite TonePcmSource with ScrcpyUplinkSource.
        runtime.setToneHz(f)
        runtime.setEnabled(true)
        ensureStartedForTone()
        publisher.setSource(TonePcmSource(f))
        PluginLog.b("Uplink") { "tone inject START ${f}Hz" }
    }

    fun stopTone() {
        runtime.setToneHz(0f)
        val src = source
        if (src != null) {
            publisher.setSource(src)
            PluginLog.b("Uplink") { "tone inject STOP → restore uplink source" }
        } else {
            PluginLog.b("Uplink") { "tone inject STOP (no uplink source)" }
        }
    }

    private fun ensureStartedForTone() {
        if (started.get()) return
        startUplink()
        // Give fanout a moment to bind.
        Thread.sleep(300)
    }
}

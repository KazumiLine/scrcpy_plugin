package io.mo.scrcpy_plugin.service

import io.mo.scrcpy_plugin.runtime.RuntimeStateHolder
import io.mo.scrcpy_plugin.video.SharedVideoPublisher
import io.mo.scrcpy_plugin.video.VideoFanoutServer
import io.mo.scrcpy_plugin.video.scrcpy.ScrcpyVideoUplinkServer
import io.mo.scrcpy_plugin.video.scrcpy.ScrcpyVideoUplinkSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class VideoUplinkController(
    private val runtime: RuntimeStateHolder,
    private val publisher: SharedVideoPublisher,
    private val uplinkServer: ScrcpyVideoUplinkServer
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val fanout = VideoFanoutServer(publisher)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var source: ScrcpyVideoUplinkSource? = null

    fun startUplink() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val src = ScrcpyVideoUplinkSource()
            source = src
            publisher.setSource(src)
            fanout.start()
            uplinkServer.start(
                target = src,
                onPacket = { frame -> publisher.onPacket(frame) },
                onLiveUplink = { publisher.markLiveUplink() },
                onUplinkIdle = { publisher.markUplinkIdle() },
                onStreamRestart = { publisher.onStreamRestart() }
            )
            if (!runtime.value.enabled) {
                runtime.setEnabled(true)
            }
        }
    }

    fun stopUplink() {
        if (!started.compareAndSet(true, false)) return
        uplinkServer.stop()
        fanout.stop()
        source?.release()
        source = null
        publisher.release()
    }

    fun isConnected(): Boolean = source?.isConnected() == true
}

package io.mo.scrcpy_plugin.runtime

import io.mo.scrcpy_plugin.runtime.audio.PcmFanoutServer
import io.mo.scrcpy_plugin.runtime.audio.ScrcpyUplinkServer
import io.mo.scrcpy_plugin.runtime.audio.ScrcpyUplinkSource
import io.mo.scrcpy_plugin.runtime.event.EventDownlinkServer
import io.mo.scrcpy_plugin.runtime.inject.AppInjector
import io.mo.scrcpy_plugin.runtime.monitor.ServiceWatcher
import io.mo.scrcpy_plugin.runtime.video.ScrcpyVideoUplinkServer
import io.mo.scrcpy_plugin.runtime.video.ScrcpyVideoUplinkSource
import io.mo.scrcpy_plugin.runtime.video.VideoFanoutServer
import kotlin.concurrent.thread

class RuntimeSession(private val config: RuntimeConfig) {

    private val eventServer = EventDownlinkServer()
    private val audioSource = ScrcpyUplinkSource()
    private val videoSource = ScrcpyVideoUplinkSource()
    private val videoFanout = VideoFanoutServer(videoSource)
    private val audioUplink = ScrcpyUplinkServer(eventServer, config.demoMode)
    private val videoUplink = ScrcpyVideoUplinkServer(eventServer, config.demoMode)
    private val pcmFanout = PcmFanoutServer(audioSource)
    @Volatile private var monitorThread: Thread? = null

    fun start() {
        RuntimeLog.i("Session", "starting inject=${config.enableInject} demo=${config.demoMode}")
        if (config.enableInject) {
            AppInjector.enableWrap()
        }
        if (config.demoMode && !config.enableInject) {
            eventServer.seedDemo(mic = true, camera = true)
        }
        eventServer.start()
        pcmFanout.start()
        videoFanout.start()
        audioUplink.start(audioSource)
        videoUplink.start(videoSource) { frame ->
            videoFanout.onPacket(frame)
        }
        val watch = config.watchProcesses || config.enableInject
        if (watch) {
            monitorThread = thread(name = "runtime-process-monitor", isDaemon = true) {
                ServiceWatcher.runLoop(config.deviceDir)
            }
        }
        RuntimeLog.i("Session", "runtime session ready")
    }

    fun stop() {
        RuntimeLog.i("Session", "stopping")
        if (config.enableInject) AppInjector.disableWrap()
        monitorThread?.interrupt()
        audioUplink.stop()
        videoUplink.stop()
        videoFanout.stop()
        pcmFanout.stop()
        eventServer.stop()
        audioSource.release()
        videoSource.release()
    }

    fun statsLine(): String {
        return "pcm_offered=${audioSource.totalOfferedBytes()} video_packets=${videoSource.totalPackets()}"
    }
}

data class RuntimeConfig(
    val demoMode: Boolean = false,
    val enableInject: Boolean = true,
    val watchProcesses: Boolean = false,
    val deviceDir: String = DEVICE_DIR
) {
    companion object {
        const val DEVICE_DIR = "/data/local/tmp/scrcpy-plugin"
    }
}

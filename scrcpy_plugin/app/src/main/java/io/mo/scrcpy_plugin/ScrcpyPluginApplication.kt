package io.mo.scrcpy_plugin

import android.app.Application
import io.mo.scrcpy_plugin.audio.SharedPcmPublisher
import io.mo.scrcpy_plugin.audio.scrcpy.ScrcpyUplinkServer
import io.mo.scrcpy_plugin.event.EventDownlinkServer
import io.mo.scrcpy_plugin.runtime.RuntimeStateHolder
import io.mo.scrcpy_plugin.service.UplinkController
import io.mo.scrcpy_plugin.service.UplinkForegroundService
import io.mo.scrcpy_plugin.service.VideoUplinkController
import io.mo.scrcpy_plugin.video.SharedVideoPublisher
import io.mo.scrcpy_plugin.video.scrcpy.ScrcpyVideoUplinkServer

class ScrcpyPluginApplication : Application() {

    private val lock = Any()
    private var _runtime: RuntimeStateHolder? = null
    private var _publisher: SharedPcmPublisher? = null
    private var _uplinkServer: ScrcpyUplinkServer? = null
    private var _uplinkController: UplinkController? = null
    private var _videoPublisher: SharedVideoPublisher? = null
    private var _videoUplinkServer: ScrcpyVideoUplinkServer? = null
    private var _videoUplinkController: VideoUplinkController? = null
    private var _eventServer: EventDownlinkServer? = null

    val runtime: RuntimeStateHolder get() = ensureGraph().runtime
    val publisher: SharedPcmPublisher get() = ensureGraph().publisher
    val uplinkServer: ScrcpyUplinkServer get() = ensureGraph().uplinkServer
    val uplinkController: UplinkController get() = ensureGraph().uplinkController
    val videoPublisher: SharedVideoPublisher get() = ensureGraph().videoPublisher
    val videoUplinkServer: ScrcpyVideoUplinkServer get() = ensureGraph().videoUplinkServer
    val videoUplinkController: VideoUplinkController get() = ensureGraph().videoUplinkController
    val eventServer: EventDownlinkServer get() = ensureGraph().eventServer

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureGraph()
        PluginLog.init(this)
        PluginLog.b("App") { "Scrcpy Plugin started (no Activity UI)" }
        uplinkController.startUplink()
        videoUplinkController.startUplink()
        eventServer.start()
        runCatching { UplinkForegroundService.start(this) }
            .onFailure { PluginLog.b("App") { "start FGS deferred/failed: ${it.message}" } }
    }

    private fun ensureGraph(): Graph {
        synchronized(lock) {
            if (_runtime != null) {
                return Graph(
                    _runtime!!, _publisher!!, _uplinkServer!!, _uplinkController!!,
                    _videoPublisher!!, _videoUplinkServer!!, _videoUplinkController!!,
                    _eventServer!!
                )
            }
            val rt = RuntimeStateHolder()
            val pub = SharedPcmPublisher(rt)
            val events = EventDownlinkServer()
            val srv = ScrcpyUplinkServer(events)
            val ctrl = UplinkController(rt, pub, srv)
            val vPub = SharedVideoPublisher()
            val vSrv = ScrcpyVideoUplinkServer(events)
            val vCtrl = VideoUplinkController(rt, vPub, vSrv)
            _runtime = rt
            _publisher = pub
            _uplinkServer = srv
            _uplinkController = ctrl
            _videoPublisher = vPub
            _videoUplinkServer = vSrv
            _videoUplinkController = vCtrl
            _eventServer = events
            return Graph(rt, pub, srv, ctrl, vPub, vSrv, vCtrl, events)
        }
    }

    private data class Graph(
        val runtime: RuntimeStateHolder,
        val publisher: SharedPcmPublisher,
        val uplinkServer: ScrcpyUplinkServer,
        val uplinkController: UplinkController,
        val videoPublisher: SharedVideoPublisher,
        val videoUplinkServer: ScrcpyVideoUplinkServer,
        val videoUplinkController: VideoUplinkController,
        val eventServer: EventDownlinkServer
    )

    companion object {
        lateinit var instance: ScrcpyPluginApplication
            private set
    }
}

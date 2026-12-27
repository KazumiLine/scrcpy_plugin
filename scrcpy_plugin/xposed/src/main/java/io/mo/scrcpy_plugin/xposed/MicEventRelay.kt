package io.mo.scrcpy_plugin.xposed
/** 程序內共用的 mic 事件協調器與發送輔助。 */
object MicEventRelay {
    private const val TAG = "ScrcpyPlugin-MicEvent"
    private val coordinator = MicEventCoordinator()

    fun onJavaStart(ctx: android.content.Context, pkg: String, sampleRate: Int, channels: Int, detail: String) {
        if (coordinator.onJavaStart() == MicEventCoordinator.Action.OPEN) {
            emit(ctx, pkg, io.mo.scrcpy_plugin.core.model.DeviceEvent.ACTION_OPEN, sampleRate, channels, "AudioRecord", detail)
        }
    }

    fun onJavaStop(ctx: android.content.Context, pkg: String, detail: String) {
        val action = coordinator.onJavaStop(
            javaStillActive = MicSessionTracker.hasActiveSession(),
            nativeActiveNow = NativeAAudioHook.isNativeRecentlyActive(),
        )
        if (action == MicEventCoordinator.Action.CLOSE) {
            emit(ctx, pkg, io.mo.scrcpy_plugin.core.model.DeviceEvent.ACTION_CLOSE, 0, 0, "AudioRecord", detail)
        }
    }

    fun onNativeState(ctx: android.content.Context, pkg: String, active: Boolean, sampleRate: Int, channels: Int) {
        when (coordinator.onNativeState(active)) {
            MicEventCoordinator.Action.OPEN ->
                emit(ctx, pkg, io.mo.scrcpy_plugin.core.model.DeviceEvent.ACTION_OPEN, sampleRate, channels, "native", "native_active")
            MicEventCoordinator.Action.CLOSE ->
                emit(ctx, pkg, io.mo.scrcpy_plugin.core.model.DeviceEvent.ACTION_CLOSE, 0, 0, "native", "native_idle")
            MicEventCoordinator.Action.NONE -> {}
        }
    }

    private fun emit(
        ctx: android.content.Context, pkg: String, action: String,
        sampleRate: Int, channels: Int, api: String, detail: String
    ) {
        android.util.Log.i(TAG, "mic $action pkg=$pkg api=$api detail=$detail")
        XBridge.emitDeviceEvent(
            ctx,
            type = io.mo.scrcpy_plugin.core.model.DeviceEvent.TYPE_MIC,
            action = action,
            packageName = pkg,
            sampleRate = sampleRate,
            channels = channels,
            api = api,
            detail = detail
        )
    }
}

package io.mo.scrcpy_plugin.runtime

import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.core.model.SourceType

/**
 * Inject FILE when:
 * - local tone test is active (`toneHz > 0`), or
 * - PC/iOS Opus uplink is live.
 * Otherwise pass through the real microphone.
 */
class SourceResolver(private val runtime: RuntimeStateHolder) {

    fun resolve(callerPackage: String): SourceType {
        if (!runtime.value.enabled) return SourceType.REAL_MIC
        if (callerPackage == Constants.APP_PACKAGE) return SourceType.REAL_MIC
        if (runtime.value.toneHz > 0f) return SourceType.FILE
        // Stopping iOS MicStream only drops TCP — without this, hooks keep injecting
        // ScrcpyUplinkSource comfort noise and the waveform never goes quiet.
        if (!runtime.value.audioUplinkLive) return SourceType.REAL_MIC
        return SourceType.FILE
    }
}

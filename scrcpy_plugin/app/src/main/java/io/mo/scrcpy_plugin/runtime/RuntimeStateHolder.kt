package io.mo.scrcpy_plugin.runtime

import io.mo.scrcpy_plugin.core.model.SourceType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class RuntimeState(
    val enabled: Boolean = false,
    val currentSourceType: SourceType = SourceType.STREAM,
    /** True while a PC/iOS Opus uplink client is connected. */
    val audioUplinkLive: Boolean = false,
    /** >0 while local sine tone injection is active (Hz). */
    val toneHz: Float = 0f
)

class RuntimeStateHolder {
    private val _flow = MutableStateFlow(RuntimeState())
    val flow: StateFlow<RuntimeState> = _flow.asStateFlow()
    val value: RuntimeState get() = _flow.value

    fun setEnabled(enabled: Boolean) = _flow.update { it.copy(enabled = enabled) }

    fun setSource(type: SourceType) = _flow.update { it.copy(currentSourceType = type) }

    fun setAudioUplinkLive(live: Boolean) = _flow.update { it.copy(audioUplinkLive = live) }

    fun setToneHz(hz: Float) = _flow.update { it.copy(toneHz = hz.coerceAtLeast(0f)) }
}

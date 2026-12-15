package io.mo.scrcpy_plugin.xposed

import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared mic-session counter for all AudioRecord hook variants (API 82 legacy + API 101).
 *
 * [MicInjectGate] and [NativeAAudioHook] must not consult only [AudioRecordHook] —
 * production builds use [LegacyAudioRecordHook], which previously never updated
 * [AudioRecordHook.hasActiveSession], so AAudio/OpenSL calls saw `recording=false`
 * and never received the PCM fanout fd (Telegram calls, WebRTC, etc.).
 */
object MicSessionTracker {
    private val activeSessions = AtomicInteger(0)

    fun onSessionStarted() {
        activeSessions.incrementAndGet()
    }

    fun onSessionStopped() {
        activeSessions.updateAndGet { v -> (v - 1).coerceAtLeast(0) }
    }

    fun hasActiveSession(): Boolean = activeSessions.get() > 0
}

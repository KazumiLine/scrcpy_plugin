package io.mo.scrcpy_plugin.event

import io.mo.scrcpy_plugin.core.ScrcpyMux

/**
 * Writes device → PC JSON on a muxed uplink socket (mic or camera lane).
 */
interface MuxDownlinkSink {
    fun isConnected(): Boolean
    fun writeEvent(json: ByteArray)
    fun writeStatus(json: ByteArray)
}

/**
 * Adapter that writes JSON through [ScrcpyMux] frame types.
 */
class MuxDownlinkSinkAdapter(
    private val connected: () -> Boolean,
    private val writeFrame: (Byte, ByteArray) -> Boolean
) : MuxDownlinkSink {
    override fun isConnected(): Boolean = connected()

    override fun writeEvent(json: ByteArray) {
        if (!isConnected()) return
        writeFrame(ScrcpyMux.TYPE_EVENT, json)
    }

    override fun writeStatus(json: ByteArray) {
        if (!isConnected()) return
        writeFrame(ScrcpyMux.TYPE_STATUS, json)
    }
}

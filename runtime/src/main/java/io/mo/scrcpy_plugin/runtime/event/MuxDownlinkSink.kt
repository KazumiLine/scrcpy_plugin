package io.mo.scrcpy_plugin.runtime.event

import io.mo.scrcpy_plugin.core.ScrcpyMux

interface MuxDownlinkSink {
    fun isConnected(): Boolean
    fun writeEvent(json: ByteArray)
    fun writeStatus(json: ByteArray)
}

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

package io.mo.scrcpy_plugin.agent

import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

object EventEmitter {
    private const val PORT = 27188

    fun cameraOpen(packageName: String) {
        send("""{"v":1,"type":"camera","action":"open","package":"$packageName","ts":0}""")
    }

    private fun send(json: String) {
        runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", PORT), 1000)
                val out: OutputStream = sock.getOutputStream()
                val bytes = json.toByteArray(Charsets.UTF_8)
                val len = java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array()
                out.write(len)
                out.write(bytes)
                out.flush()
            }
        }
    }
}

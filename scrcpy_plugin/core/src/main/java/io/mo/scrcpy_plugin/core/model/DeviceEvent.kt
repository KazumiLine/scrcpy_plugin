package io.mo.scrcpy_plugin.core.model

/**
 * Device → PC control event (mic/camera open/close).
 *
 * Transport: SCP2 mux on mic/camera uplink sockets
 * (`TYPE_EVENT` / `TYPE_STATUS` JSON payloads).
 */
data class DeviceEvent(
    val type: String,
    val action: String,
    val packageName: String,
    val ts: Long = System.currentTimeMillis(),
    val sampleRate: Int? = null,
    val channels: Int? = null,
    val api: String? = null,
    val extras: Map<String, String> = emptyMap()
) {
    fun toJson(): String = buildString {
        append('{')
        append("\"v\":1")
        append(",\"type\":").append(jsonString(type))
        append(",\"action\":").append(jsonString(action))
        append(",\"package\":").append(jsonString(packageName))
        append(",\"ts\":").append(ts)
        sampleRate?.let { append(",\"sample_rate\":").append(it) }
        channels?.let { append(",\"channels\":").append(it) }
        api?.let { append(",\"api\":").append(jsonString(it)) }
        if (extras.isNotEmpty()) {
            append(",\"extras\":{")
            extras.entries.forEachIndexed { i, (k, v) ->
                if (i > 0) append(',')
                append(jsonString(k)).append(':').append(jsonString(v))
            }
            append('}')
        }
        append('}')
    }

    companion object {
        const val TYPE_MIC = "mic"
        const val TYPE_CAMERA = "camera"
        /** PC ↔ device status query on the event stream (and ContentProvider). */
        const val TYPE_STATUS = "status"
        const val ACTION_OPEN = "open"
        const val ACTION_CLOSE = "close"
        const val ACTION_GET = "get"

        /** JSON for mic mux channel status reply. */
        fun micStatusSnapshotJson(
            micActive: Boolean,
            micPackage: String? = null,
            ts: Long = System.currentTimeMillis()
        ): String = buildString {
            append('{')
            append("\"v\":1")
            append(",\"type\":").append(jsonString(TYPE_STATUS))
            append(",\"action\":").append(jsonString(ACTION_GET))
            append(",\"ts\":").append(ts)
            append(",\"mic\":").append(micActive)
            micPackage?.takeIf { it.isNotEmpty() }?.let {
                append(",\"mic_package\":").append(jsonString(it))
            }
            append('}')
        }

        /** JSON for camera mux channel status reply. */
        fun cameraStatusSnapshotJson(
            cameraActive: Boolean,
            cameraPackage: String? = null,
            ts: Long = System.currentTimeMillis()
        ): String = buildString {
            append('{')
            append("\"v\":1")
            append(",\"type\":").append(jsonString(TYPE_STATUS))
            append(",\"action\":").append(jsonString(ACTION_GET))
            append(",\"ts\":").append(ts)
            append(",\"camera\":").append(cameraActive)
            cameraPackage?.takeIf { it.isNotEmpty() }?.let {
                append(",\"camera_package\":").append(jsonString(it))
            }
            append('}')
        }

        /** JSON for [TYPE_STATUS]/[ACTION_GET] snapshot reply (legacy event port). */
        fun statusSnapshotJson(
            micActive: Boolean,
            cameraActive: Boolean,
            micPackage: String? = null,
            cameraPackage: String? = null,
            ts: Long = System.currentTimeMillis()
        ): String = buildString {
            append('{')
            append("\"v\":1")
            append(",\"type\":").append(jsonString(TYPE_STATUS))
            append(",\"action\":").append(jsonString(ACTION_GET))
            append(",\"ts\":").append(ts)
            append(",\"mic\":").append(micActive)
            append(",\"camera\":").append(cameraActive)
            micPackage?.takeIf { it.isNotEmpty() }?.let {
                append(",\"mic_package\":").append(jsonString(it))
            }
            cameraPackage?.takeIf { it.isNotEmpty() }?.let {
                append(",\"camera_package\":").append(jsonString(it))
            }
            append(",\"extras\":{")
            append(jsonString("detail")).append(':').append(jsonString("snapshot"))
            append('}')
            append('}')
        }

        private fun jsonString(s: String): String {
            val escaped = s
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")
            return "\"$escaped\""
        }

        /** Best-effort parse of downlink JSON (ingest / provider). */
        fun fromJson(json: String): DeviceEvent? {
            return try {
                val o = org.json.JSONObject(json)
                val type = o.optString("type", "")
                val action = o.optString("action", "")
                if (type.isEmpty() || action.isEmpty()) return null
                val extrasObj = o.optJSONObject("extras")
                val extras = buildMap<String, String> {
                    if (extrasObj != null) {
                        extrasObj.keys().forEach { k ->
                            val v = extrasObj.optString(k, null) ?: return@forEach
                            put(k, v)
                        }
                    }
                }
                DeviceEvent(
                    type = type,
                    action = action,
                    packageName = o.optString("package", "unknown"),
                    ts = o.optLong("ts", System.currentTimeMillis()),
                    sampleRate = o.optInt("sample_rate", 0).takeIf { it > 0 },
                    channels = o.optInt("channels", 0).takeIf { it > 0 },
                    api = o.optString("api").takeIf { it.isNotEmpty() },
                    extras = extras
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

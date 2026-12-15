package io.mo.scrcpy_plugin.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import io.mo.scrcpy_plugin.ScrcpyPluginApplication
import io.mo.scrcpy_plugin.core.Constants
import io.mo.scrcpy_plugin.runtime.SourceResolver

class RuntimeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val pkg = selectionArgs?.firstOrNull() ?: ""
        val src = app().let { SourceResolver(it.runtime).resolve(pkg) }
        return MatrixCursor(arrayOf("source", "group_id", "audio_id", "global_switch"))
            .apply { addRow(arrayOf(src.name, "", "", 1)) }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        when (method) {
            Constants.METHOD_XPOSED_PING -> {
                val pkg = extras?.getString("package") ?: arg ?: callingPackage ?: "unknown"
                val now = extras?.getLong("time")?.takeIf { it > 0L } ?: System.currentTimeMillis()
                val prefs = context?.getSharedPreferences(Constants.XPOSED_STATUS_PREFS, Context.MODE_PRIVATE)
                val api = extras?.getInt("api") ?: 101
                prefs?.edit()
                    ?.putLong(Constants.XPOSED_STATUS_LAST_PING, now)
                    ?.putString(Constants.XPOSED_STATUS_LAST_PACKAGE, pkg)
                    ?.putInt(Constants.XPOSED_STATUS_API, api)
                    ?.apply()
                return Bundle().apply { putBoolean("ok", true) }
            }
            Constants.METHOD_AUDIO_INTERCEPT -> {
                val pkg = extras?.getString("package") ?: arg ?: callingPackage ?: "unknown"
                val now = extras?.getLong("time")?.takeIf { it > 0L } ?: System.currentTimeMillis()
                val deltaReads = extras?.getInt("delta_reads") ?: 0
                val deltaBytes = extras?.getLong("delta_bytes") ?: 0L
                val prefs = context?.getSharedPreferences(Constants.AUDIO_STATS_PREFS, Context.MODE_PRIVATE)
                val oldReads = prefs?.getLong(Constants.AUDIO_STATS_TOTAL_READS, 0L) ?: 0L
                val oldBytes = prefs?.getLong(Constants.AUDIO_STATS_TOTAL_BYTES, 0L) ?: 0L
                prefs?.edit()
                    ?.putLong(Constants.AUDIO_STATS_TOTAL_READS, oldReads + deltaReads)
                    ?.putLong(Constants.AUDIO_STATS_TOTAL_BYTES, oldBytes + deltaBytes)
                    ?.putLong(Constants.AUDIO_STATS_LAST_INTERCEPT, now)
                    ?.putString(Constants.AUDIO_STATS_LAST_PACKAGE, pkg)
                    ?.putInt(Constants.AUDIO_STATS_LAST_SAMPLE_RATE, extras?.getInt("sample_rate") ?: 0)
                    ?.putInt(Constants.AUDIO_STATS_LAST_CHANNELS, extras?.getInt("channels") ?: 0)
                    ?.apply()
                return Bundle().apply { putBoolean("ok", true) }
            }
            Constants.METHOD_VIDEO_INTERCEPT -> {
                val pkg = extras?.getString("package") ?: arg ?: callingPackage ?: "unknown"
                val now = extras?.getLong("time")?.takeIf { it > 0L } ?: System.currentTimeMillis()
                val deltaFrames = extras?.getInt("delta_frames") ?: 0
                val deltaBytes = extras?.getLong("delta_bytes") ?: 0L
                val prefs = context?.getSharedPreferences(Constants.VIDEO_STATS_PREFS, Context.MODE_PRIVATE)
                val oldFrames = prefs?.getLong(Constants.VIDEO_STATS_TOTAL_FRAMES, 0L) ?: 0L
                val oldBytes = prefs?.getLong(Constants.VIDEO_STATS_TOTAL_BYTES, 0L) ?: 0L
                prefs?.edit()
                    ?.putLong(Constants.VIDEO_STATS_TOTAL_FRAMES, oldFrames + deltaFrames)
                    ?.putLong(Constants.VIDEO_STATS_TOTAL_BYTES, oldBytes + deltaBytes)
                    ?.putLong(Constants.VIDEO_STATS_LAST_INTERCEPT, now)
                    ?.putString(Constants.VIDEO_STATS_LAST_PACKAGE, pkg)
                    ?.putInt(Constants.VIDEO_STATS_LAST_WIDTH, extras?.getInt("width") ?: 0)
                    ?.putInt(Constants.VIDEO_STATS_LAST_HEIGHT, extras?.getInt("height") ?: 0)
                    ?.putString(Constants.VIDEO_STATS_LAST_CODEC, extras?.getString("codec") ?: "")
                    ?.apply()
                return Bundle().apply { putBoolean("ok", true) }
            }
            Constants.METHOD_DEVICE_EVENT -> {
                val type = extras?.getString("type") ?: return Bundle().apply { putBoolean("ok", false) }
                val action = extras?.getString("action") ?: return Bundle().apply { putBoolean("ok", false) }
                val pkg = extras?.getString("package") ?: arg ?: callingPackage ?: "unknown"
                val now = extras?.getLong("time")?.takeIf { it > 0L } ?: System.currentTimeMillis()
                val event = io.mo.scrcpy_plugin.core.model.DeviceEvent(
                    type = type,
                    action = action,
                    packageName = pkg,
                    ts = now,
                    sampleRate = extras?.getInt("sample_rate")?.takeIf { it > 0 },
                    channels = extras?.getInt("channels")?.takeIf { it > 0 },
                    api = extras?.getString("api"),
                    extras = buildMap {
                        extras?.getString("camera_id")?.let { put("camera_id", it) }
                        extras?.getString("detail")?.let { put("detail", it) }
                    }
                )
                app().eventServer.publish(event)
                return Bundle().apply { putBoolean("ok", true) }
            }
            Constants.METHOD_DEVICE_STATUS -> {
                val snap = app().eventServer.statusSnapshotJson()
                val o = org.json.JSONObject(snap)
                return Bundle().apply {
                    putBoolean("ok", true)
                    putBoolean("mic", o.optBoolean("mic", false))
                    putBoolean("camera", o.optBoolean("camera", false))
                    putString("mic_package", o.optString("mic_package").ifEmpty { null })
                    putString("camera_package", o.optString("camera_package").ifEmpty { null })
                    putString("json", snap)
                }
            }
            Constants.METHOD_TONE_START -> {
                val hz = extras?.getFloat("hz")
                    ?: extras?.getDouble("hz")?.toFloat()
                    ?: arg?.toFloatOrNull()
                    ?: 400f
                app().uplinkController.startTone(hz)
                return Bundle().apply {
                    putBoolean("ok", true)
                    putFloat("hz", hz)
                    putString("source", "TONE")
                }
            }
            Constants.METHOD_TONE_STOP -> {
                app().uplinkController.stopTone()
                return Bundle().apply { putBoolean("ok", true) }
            }
            Constants.METHOD_TONE_STATUS -> {
                val st = app().runtime.value
                return Bundle().apply {
                    putBoolean("ok", true)
                    putFloat("tone_hz", st.toneHz)
                    putBoolean("tone_active", st.toneHz > 0f)
                    putBoolean("enabled", st.enabled)
                    putBoolean("audio_uplink_live", st.audioUplinkLive)
                    putString("source_type", st.currentSourceType.name)
                }
            }
        }
        return super.call(method, arg, extras)
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/scrcpy.runtime"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun app(): ScrcpyPluginApplication =
        context!!.applicationContext as ScrcpyPluginApplication
}

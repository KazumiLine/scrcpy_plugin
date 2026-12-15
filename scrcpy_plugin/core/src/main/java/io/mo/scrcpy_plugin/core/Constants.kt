package io.mo.scrcpy_plugin.core

object Constants {
    const val APP_PACKAGE = "io.mo.scrcpy_plugin"
    const val APP_NAME = "Scrcpy Plugin"

    const val PROVIDER_RUNTIME = "io.mo.scrcpy_plugin.provider.runtime"
    const val PROVIDER_PCM = "io.mo.scrcpy_plugin.provider.pcm"
    const val PROVIDER_VIDEO = "io.mo.scrcpy_plugin.provider.video"

    const val NOTIF_CHANNEL_ID = "scrcpy_plugin_running"
    const val NOTIF_ID = 0x534350 /* 'SCP' */

    // scrcpy PR #6439 client-audio uplink
    // adb forward tcp:27184 localabstract:scrcpy_plugin_uplink
    const val SCRCPY_UPLINK_SOCKET = "scrcpy_plugin_uplink"
    const val SCRCPY_UPLINK_TCP_PORT = 27184
    const val SCRCPY_UPLINK_SAMPLE_RATE = 48_000
    const val SCRCPY_UPLINK_CHANNELS = 2

    // scrcpy-style video uplink (direction reversed: PC → device)
    // adb forward tcp:27185 localabstract:scrcpy_plugin_video_uplink
    const val SCRCPY_VIDEO_UPLINK_SOCKET = "scrcpy_plugin_video_uplink"
    const val SCRCPY_VIDEO_UPLINK_TCP_PORT = 27185

    // Fan-out of encoded video to hooked processes (bypasses ContentProvider visibility).
    // Prefer TCP loopback: abstract LocalSocket is blocked by SELinux MLS across apps.
    const val SCRCPY_VIDEO_FANOUT_SOCKET = "scrcpy_plugin_video_fanout"
    const val SCRCPY_VIDEO_FANOUT_TCP_PORT = 27186

    // Fan-out of PCM16 to hooked processes (same ContentProvider bypass as video).
    // Wire: client sends [u32 BE sr][u32 BE ch], then reads raw PCM16 LE.
    const val SCRCPY_PCM_FANOUT_TCP_PORT = 27189

    // Hook processes → plugin event ingest (TCP loopback; avoids ContentProvider visibility).
    const val SCRCPY_EVENTS_INGEST_TCP_PORT = 27188
    const val METHOD_DEVICE_EVENT = "device_event"
    /** Query current mic/camera active state (same payload as event-stream status.get). */
    const val METHOD_DEVICE_STATUS = "device_status"

    const val XPOSED_STATUS_PREFS = "xposed_status"
    const val XPOSED_STATUS_LAST_PING = "last_ping"
    const val XPOSED_STATUS_LAST_PACKAGE = "last_package"
    const val XPOSED_STATUS_API = "api"
    const val METHOD_XPOSED_PING = "xposed_ping"

    const val AUDIO_STATS_PREFS = "audio_intercept_stats"
    const val AUDIO_STATS_TOTAL_READS = "total_reads"
    const val AUDIO_STATS_TOTAL_BYTES = "total_bytes"
    const val AUDIO_STATS_LAST_INTERCEPT = "last_intercept_ms"
    const val AUDIO_STATS_LAST_PACKAGE = "last_package"
    const val AUDIO_STATS_LAST_SAMPLE_RATE = "last_sample_rate"
    const val AUDIO_STATS_LAST_CHANNELS = "last_channels"
    const val METHOD_AUDIO_INTERCEPT = "audio_intercept"

    /** Debug: start/stop local sine injection (bypasses PC Opus uplink). */
    const val METHOD_TONE_START = "tone_start"
    const val METHOD_TONE_STOP = "tone_stop"
    const val METHOD_TONE_STATUS = "tone_status"

    const val VIDEO_STATS_PREFS = "video_intercept_stats"
    const val VIDEO_STATS_TOTAL_FRAMES = "total_frames"
    const val VIDEO_STATS_TOTAL_BYTES = "total_bytes"
    const val VIDEO_STATS_LAST_INTERCEPT = "last_intercept_ms"
    const val VIDEO_STATS_LAST_PACKAGE = "last_package"
    const val VIDEO_STATS_LAST_WIDTH = "last_width"
    const val VIDEO_STATS_LAST_HEIGHT = "last_height"
    const val VIDEO_STATS_LAST_CODEC = "last_codec"
    const val METHOD_VIDEO_INTERCEPT = "video_intercept"
}

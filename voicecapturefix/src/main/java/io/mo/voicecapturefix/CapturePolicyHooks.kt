package io.mo.voicecapturefix

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.telecom.Connection
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * Java-layer hooks for scrcpy audio capture:
 * - playback: rewrite usage/capture policy so AudioPlaybackCapture can see VoIP audio
 * - output (REMOTE_SUBMIX): force normal media routing instead of communication path
 */
object CapturePolicyHooks {

    private const val TAG = VoiceCaptureFixEntry.TAG

    private const val STREAM_VOICE_CALL = 0
    private const val STREAM_MUSIC = 3
    private const val CAPTURE_PRESET_VOICE_COMMUNICATION = 7
    private const val CAPTURE_PRESET_MIC = 1

    @Volatile private var installed = false

    fun install(pkg: String) {
        if (installed) return
        installed = true

        hookBuilderSetUsage()
        hookBuilderSetContentType()
        hookBuilderSetLegacyStreamType()
        hookBuilderSetCapturePreset()
        hookBuilderSetAllowedCapturePolicy()
        hookBuilderBuild()
        hookAudioTrackConstructors()
        hookAudioTrackBuilderSetAudioAttributes()
        hookAudioRecordConstructors()
        hookAudioManagerSetAllowedCapturePolicy()
        hookAudioFocus()
        hookCommunicationRouting()
        hookPreferredDevice()
        hookBluetoothScoOn()
        hookAudioRecordBuilderSetAudioSource()
        hookObserveOnly()
        XposedBridge.log("$TAG: Java capture-policy hooks ready ($pkg)")
    }

    fun rewrite(attrs: AudioAttributes?): AudioAttributes? {
        if (attrs == null) return null

        val needUsage = attrs.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
        val needContentType = attrs.contentType == AudioAttributes.CONTENT_TYPE_SPEECH
        val needPolicy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            attrs.allowedCapturePolicy != AudioAttributes.ALLOW_CAPTURE_BY_ALL
        if (!needUsage && !needContentType && !needPolicy) return attrs

        val builder = AudioAttributes.Builder(attrs)
        if (needUsage) {
            XposedBridge.log(
                "$TAG: rewrite usage VOICE_COMMUNICATION -> MEDIA"
            )
            builder.setUsage(AudioAttributes.USAGE_MEDIA)
        }
        if (needContentType) {
            XposedBridge.log(
                "$TAG: rewrite contentType SPEECH -> MUSIC"
            )
            builder.setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        }
        if (needPolicy) {
            XposedBridge.log(
                "$TAG: rewrite capturePolicy ${attrs.allowedCapturePolicy} -> ALLOW_CAPTURE_BY_ALL"
            )
            builder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
        }
        return builder.build()
    }

    private fun hookBuilderSetUsage() {
        XposedHelpers.findAndHookMethod(
            AudioAttributes.Builder::class.java,
            "setUsage",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val usage = param.args[0] as Int
                    if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                        param.args[0] = AudioAttributes.USAGE_MEDIA
                        XposedBridge.log("$TAG: Builder.setUsage VOICE_COMMUNICATION -> MEDIA")
                    }
                }
            }
        )
    }

    private fun hookBuilderSetContentType() {
        XposedHelpers.findAndHookMethod(
            AudioAttributes.Builder::class.java,
            "setContentType",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val contentType = param.args[0] as Int
                    if (contentType == AudioAttributes.CONTENT_TYPE_SPEECH) {
                        param.args[0] = AudioAttributes.CONTENT_TYPE_MUSIC
                        XposedBridge.log("$TAG: Builder.setContentType SPEECH -> MUSIC")
                    }
                }
            }
        )
    }

    private fun hookBuilderSetLegacyStreamType() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioAttributes.Builder::class.java,
                "setLegacyStreamType",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val streamType = param.args[0] as Int
                        if (streamType == STREAM_VOICE_CALL) {
                            param.args[0] = STREAM_MUSIC
                            XposedBridge.log("$TAG: Builder.setLegacyStreamType VOICE_CALL -> MUSIC")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setLegacyStreamType hook skipped: ${it.message}")
        }
    }

    private fun hookBuilderSetCapturePreset() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioAttributes.Builder::class.java,
                "setCapturePreset",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val preset = param.args[0] as Int
                        if (preset == CAPTURE_PRESET_VOICE_COMMUNICATION) {
                            param.args[0] = CAPTURE_PRESET_MIC
                            XposedBridge.log("$TAG: Builder.setCapturePreset VOICE_COMMUNICATION -> MIC")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setCapturePreset hook skipped: ${it.message}")
        }
    }

    private fun hookBuilderSetAllowedCapturePolicy() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        XposedHelpers.findAndHookMethod(
            AudioAttributes.Builder::class.java,
            "setAllowedCapturePolicy",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val policy = param.args[0] as Int
                    if (policy != AudioAttributes.ALLOW_CAPTURE_BY_ALL) {
                        param.args[0] = AudioAttributes.ALLOW_CAPTURE_BY_ALL
                        XposedBridge.log(
                            "$TAG: Builder.setAllowedCapturePolicy $policy -> ALLOW_CAPTURE_BY_ALL"
                        )
                    }
                }
            }
        )
    }

    private fun hookBuilderBuild() {
        XposedHelpers.findAndHookMethod(
            AudioAttributes.Builder::class.java,
            "build",
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching {
                            XposedHelpers.callMethod(
                                param.thisObject,
                                "setAllowedCapturePolicy",
                                AudioAttributes.ALLOW_CAPTURE_BY_ALL
                            )
                        }
                    }
                    val usage = runCatching {
                        XposedHelpers.getIntField(param.thisObject, "mUsage")
                    }.getOrNull()
                    if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION) {
                        runCatching {
                            XposedHelpers.callMethod(
                                param.thisObject,
                                "setUsage",
                                AudioAttributes.USAGE_MEDIA
                            )
                        }
                    }
                    val contentType = runCatching {
                        XposedHelpers.getIntField(param.thisObject, "mContentType")
                    }.getOrNull()
                    if (contentType == AudioAttributes.CONTENT_TYPE_SPEECH) {
                        runCatching {
                            XposedHelpers.callMethod(
                                param.thisObject,
                                "setContentType",
                                AudioAttributes.CONTENT_TYPE_MUSIC
                            )
                        }
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val attrs = param.result as? AudioAttributes ?: return
                    val fixed = rewrite(attrs) ?: return
                    if (fixed !== attrs) param.result = fixed
                }
            }
        )
    }

    private fun hookAudioTrackConstructors() {
        XposedBridge.hookAllConstructors(
            AudioTrack::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    if (args.isNotEmpty() && args[0] is Int) {
                        val streamType = args[0] as Int
                        if (streamType == STREAM_VOICE_CALL) {
                            args[0] = STREAM_MUSIC
                            XposedBridge.log("$TAG: AudioTrack.<init> stream VOICE_CALL -> MUSIC")
                        }
                    }
                    for (i in args.indices) {
                        val a = args[i]
                        if (a is AudioAttributes) {
                            val fixed = rewrite(a)
                            if (fixed != null && fixed !== a) {
                                args[i] = fixed
                                XposedBridge.log("$TAG: AudioTrack.<init> attrs rewritten arg[$i]")
                            }
                        }
                    }
                }
            }
        )
    }

    private fun hookAudioTrackBuilderSetAudioAttributes() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack.Builder::class.java,
                "setAudioAttributes",
                AudioAttributes::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val attrs = param.args[0] as? AudioAttributes ?: return
                        val fixed = rewrite(attrs) ?: return
                        if (fixed !== attrs) {
                            param.args[0] = fixed
                            XposedBridge.log("$TAG: AudioTrack.Builder.setAudioAttributes rewritten")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: AudioTrack.Builder.setAudioAttributes hook skipped: ${it.message}")
        }
    }

    private fun hookAudioRecordConstructors() {
        XposedBridge.hookAllConstructors(
            AudioRecord::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    if (args.isNotEmpty() && args[0] is Int) {
                        val source = args[0] as Int
                        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                            args[0] = MediaRecorder.AudioSource.MIC
                            XposedBridge.log("$TAG: AudioRecord.<init> VOICE_COMMUNICATION -> MIC")
                        }
                    }
                }
            }
        )
    }

    private fun hookAudioManagerSetAllowedCapturePolicy() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "setAllowedCapturePolicy",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val policy = param.args[0] as Int
                        if (policy != AudioAttributes.ALLOW_CAPTURE_BY_ALL) {
                            param.args[0] = AudioAttributes.ALLOW_CAPTURE_BY_ALL
                            XposedBridge.log(
                                "$TAG: AudioManager.setAllowedCapturePolicy $policy -> ALL"
                            )
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: AudioManager.setAllowedCapturePolicy hook skipped: ${it.message}")
        }
    }

    private fun hookAudioFocus() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "requestAudioFocus",
                AudioFocusRequest::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                        XposedBridge.log("$TAG: requestAudioFocus -> faked grant")
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: requestAudioFocus hook skipped: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "requestAudioFocus",
                AudioManager.OnAudioFocusChangeListener::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                        XposedBridge.log("$TAG: requestAudioFocus(legacy) -> faked grant")
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: requestAudioFocus(legacy) hook skipped: ${it.message}")
        }
    }

    /**
     * Keep call playback on the normal media output path so scrcpy
     * REMOTE_SUBMIX (`--audio-source=output`) can receive it.
     */
    private fun hookCommunicationRouting() {
        XposedHelpers.findAndHookMethod(
            AudioManager::class.java,
            "setMode",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val mode = param.args[0] as Int
                    if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL) {
                        param.args[0] = AudioManager.MODE_NORMAL
                        XposedBridge.log("$TAG: AudioManager.setMode $mode -> MODE_NORMAL")
                    }
                }
            }
        )

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "setCommunicationDevice",
                AudioDeviceInfo::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = true
                        XposedBridge.log("$TAG: AudioManager.setCommunicationDevice ignored (media route forced)")
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setCommunicationDevice hook skipped: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "setSpeakerphoneOn",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val on = param.args[0] as Boolean
                        if (!on) {
                            param.args[0] = true
                            XposedBridge.log("$TAG: AudioManager.setSpeakerphoneOn(false) -> true")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setSpeakerphoneOn hook skipped: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "startBluetoothSco",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = null
                        XposedBridge.log("$TAG: AudioManager.startBluetoothSco ignored (media route forced)")
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: startBluetoothSco hook skipped: ${it.message}")
        }

        XposedBridge.log("$TAG: communication routing forced to media output")
    }

    /**
     * WhatsApp pins tracks/records to a specific AudioDeviceInfo (earpiece / BT) via
     * setPreferredDevice, which bypasses the media-route override above.
     * Ignore the request (return true) so the default media route stays in effect;
     * same policy as setCommunicationDevice.
     */
    private fun hookPreferredDevice() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioTrack::class.java,
                "setPreferredDevice",
                AudioDeviceInfo::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dev = param.args[0] as? AudioDeviceInfo
                        param.result = true
                        XposedBridge.log(
                            "$TAG: AudioTrack.setPreferredDevice ignored (type=${dev?.type}, id=${dev?.id})"
                        )
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: AudioTrack.setPreferredDevice hook skipped: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioRecord::class.java,
                "setPreferredDevice",
                AudioDeviceInfo::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dev = param.args[0] as? AudioDeviceInfo
                        param.result = true
                        XposedBridge.log(
                            "$TAG: AudioRecord.setPreferredDevice ignored (type=${dev?.type}, id=${dev?.id})"
                        )
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: AudioRecord.setPreferredDevice hook skipped: ${it.message}")
        }
    }

    /** startBluetoothSco is already ignored; also ignore setBluetoothScoOn(true). */
    private fun hookBluetoothScoOn() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioManager::class.java,
                "setBluetoothScoOn",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val on = param.args[0] as Boolean
                        if (on) {
                            param.result = null
                            XposedBridge.log("$TAG: AudioManager.setBluetoothScoOn(true) ignored (media route forced)")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setBluetoothScoOn hook skipped: ${it.message}")
        }
    }

    /** Builder path counterpart of the AudioRecord constructor hook. */
    private fun hookAudioRecordBuilderSetAudioSource() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioRecord.Builder::class.java,
                "setAudioSource",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val source = param.args[0] as Int
                        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                            param.args[0] = MediaRecorder.AudioSource.MIC
                            XposedBridge.log("$TAG: AudioRecord.Builder.setAudioSource VOICE_COMMUNICATION -> MIC")
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: AudioRecord.Builder.setAudioSource hook skipped: ${it.message}")
        }
    }

    /** Log-only hooks (no behavior change) to gather evidence for later rounds. */
    private fun hookObserveOnly() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                AudioAttributes.Builder::class.java,
                "setFlags",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val flags = param.args[0] as Int
                        XposedBridge.log(
                            "$TAG: [observe] AudioAttributes.Builder.setFlags 0x${Integer.toHexString(flags)}"
                        )
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setFlags observe hook skipped: ${it.message}")
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                Connection::class.java,
                "setAudioModeIsVoip",
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        XposedBridge.log(
                            "$TAG: [observe] Connection.setAudioModeIsVoip(${param.args[0]})"
                        )
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("$TAG: setAudioModeIsVoip observe hook skipped: ${it.message}")
        }
    }
}

#include "capture_aaudio.h"

#include <jni.h>

extern "C" JNIEXPORT jint JNICALL
Java_io_mo_voicecapturefix_NativeAAudioCaptureHook_nativeInstall(JNIEnv*, jclass) {
    return voice_capture_aaudio_install();
}

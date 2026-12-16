#include "capture_aaudio.h"
#include "capture_opensl.h"

#include <jni.h>

extern "C" JNIEXPORT jint JNICALL
Java_io_mo_voicecapturefix_NativeAAudioCaptureHook_nativeInstall(JNIEnv*, jclass) {
    return voice_capture_aaudio_install();
}

extern "C" JNIEXPORT jint JNICALL
Java_io_mo_voicecapturefix_NativeAAudioCaptureHook_nativeInstallOpenSL(JNIEnv*, jclass) {
    return voice_capture_opensl_install();
}

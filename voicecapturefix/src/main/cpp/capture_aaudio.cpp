#include "capture_aaudio.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <shadowhook.h>

#include <atomic>

#define LOG_TAG "VoiceCaptureFix-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using set_usage_fn = void (*)(AAudioStreamBuilder*, aaudio_usage_t);
using set_content_type_fn = void (*)(AAudioStreamBuilder*, aaudio_content_type_t);
using set_policy_fn = void (*)(AAudioStreamBuilder*, aaudio_allowed_capture_policy_t);
using open_stream_fn = aaudio_result_t (*)(AAudioStreamBuilder*, AAudioStream**);

set_usage_fn g_orig_setUsage = nullptr;
set_content_type_fn g_orig_setContentType = nullptr;
set_policy_fn g_orig_setAllowedCapturePolicy = nullptr;
open_stream_fn g_orig_openStream = nullptr;

void* g_stub_setUsage = nullptr;
void* g_stub_setContentType = nullptr;
void* g_stub_setPolicy = nullptr;
void* g_stub_openStream = nullptr;

std::atomic<bool> g_installed{false};

void my_setUsage(AAudioStreamBuilder* builder, aaudio_usage_t usage) {
    if (usage == AAUDIO_USAGE_VOICE_COMMUNICATION) {
        LOGI("AAudioStreamBuilder_setUsage VOICE_COMMUNICATION -> MEDIA");
        usage = AAUDIO_USAGE_MEDIA;
    }
    if (g_orig_setUsage) {
        g_orig_setUsage(builder, usage);
    }
}

void my_setContentType(AAudioStreamBuilder* builder, aaudio_content_type_t contentType) {
    if (contentType == AAUDIO_CONTENT_TYPE_SPEECH) {
        LOGI("AAudioStreamBuilder_setContentType SPEECH -> MUSIC");
        contentType = AAUDIO_CONTENT_TYPE_MUSIC;
    }
    if (g_orig_setContentType) {
        g_orig_setContentType(builder, contentType);
    }
}

void my_setAllowedCapturePolicy(
    AAudioStreamBuilder* builder,
    aaudio_allowed_capture_policy_t /*policy*/
) {
    if (g_orig_setAllowedCapturePolicy) {
        g_orig_setAllowedCapturePolicy(builder, AAUDIO_ALLOW_CAPTURE_BY_ALL);
    }
}

aaudio_result_t my_openStream(AAudioStreamBuilder* builder, AAudioStream** stream) {
    // Apps that never call setAllowedCapturePolicy still get a capturable stream.
    if (g_orig_setAllowedCapturePolicy) {
        g_orig_setAllowedCapturePolicy(builder, AAUDIO_ALLOW_CAPTURE_BY_ALL);
    }
    if (!g_orig_openStream) {
        return AAUDIO_ERROR_INVALID_HANDLE;
    }
    return g_orig_openStream(builder, stream);
}

}  // namespace

int voice_capture_aaudio_install() {
    bool expected = false;
    if (!g_installed.compare_exchange_strong(expected, true)) {
        return 0;
    }

    g_stub_setUsage = shadowhook_hook_sym_name(
        "libaaudio.so",
        "AAudioStreamBuilder_setUsage",
        reinterpret_cast<void*>(my_setUsage),
        reinterpret_cast<void**>(&g_orig_setUsage)
    );
    if (g_stub_setUsage == nullptr) {
        int err = shadowhook_get_errno();
        const char* msg = shadowhook_to_errmsg(err);
        LOGE("hook setUsage failed: err=%d %s", err, msg ? msg : "?");
        g_installed.store(false);
        return -1;
    }
    LOGI("hooked AAudioStreamBuilder_setUsage");

    g_stub_setContentType = shadowhook_hook_sym_name(
        "libaaudio.so",
        "AAudioStreamBuilder_setContentType",
        reinterpret_cast<void*>(my_setContentType),
        reinterpret_cast<void**>(&g_orig_setContentType)
    );
    if (g_stub_setContentType == nullptr) {
        int err = shadowhook_get_errno();
        const char* msg = shadowhook_to_errmsg(err);
        LOGW("hook setContentType failed: err=%d %s", err, msg ? msg : "?");
    } else {
        LOGI("hooked AAudioStreamBuilder_setContentType");
    }

    g_stub_setPolicy = shadowhook_hook_sym_name(
        "libaaudio.so",
        "AAudioStreamBuilder_setAllowedCapturePolicy",
        reinterpret_cast<void*>(my_setAllowedCapturePolicy),
        reinterpret_cast<void**>(&g_orig_setAllowedCapturePolicy)
    );
    if (g_stub_setPolicy == nullptr) {
        int err = shadowhook_get_errno();
        const char* msg = shadowhook_to_errmsg(err);
        // Older devices may lack this symbol; keep setUsage/openStream if possible.
        LOGW("hook setAllowedCapturePolicy failed: err=%d %s", err, msg ? msg : "?");
    } else {
        LOGI("hooked AAudioStreamBuilder_setAllowedCapturePolicy");
    }

    g_stub_openStream = shadowhook_hook_sym_name(
        "libaaudio.so",
        "AAudioStreamBuilder_openStream",
        reinterpret_cast<void*>(my_openStream),
        reinterpret_cast<void**>(&g_orig_openStream)
    );
    if (g_stub_openStream == nullptr) {
        int err = shadowhook_get_errno();
        const char* msg = shadowhook_to_errmsg(err);
        LOGW("hook openStream failed: err=%d %s", err, msg ? msg : "?");
    } else {
        LOGI("hooked AAudioStreamBuilder_openStream");
    }

    return 0;
}

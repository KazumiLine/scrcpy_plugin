#include "glass_aaudio.h"
#include "glass_audiorecord.h"
#include "glass_opensl.h"
#include "glass_log.h"
#include "agent_camera.h"
#include "agent_targets.h"

#include <shadowhook.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <atomic>
#include <pthread.h>
#include <unistd.h>

void connect_pcm_fanout(int32_t sample_rate, int32_t channels);
void emit_mic_open_once();
void install_camera_java_hooks_async();
void install_agent_bootstrap_async();

namespace {

std::atomic<bool> g_started{false};

static void wait_for_cmdline_ready() {
    for (int i = 0; i < 40; ++i) {
        if (agent_in_cameraserver()) return;
        char cmdline[256] = {};
        int fd = ::open("/proc/self/cmdline", O_RDONLY);
        if (fd >= 0) {
            ssize_t n = ::read(fd, cmdline, sizeof(cmdline) - 1);
            ::close(fd);
            if (n > 0 && cmdline[0] != '\0' && ::strstr(cmdline, "app_process") == nullptr &&
                ::strstr(cmdline, "scrcpy_plugin.runtime") == nullptr) {
                return;
            }
        }
        usleep(50'000);
    }
}

void* agent_thread(void*) {
    wait_for_cmdline_ready();

    if (agent_in_cameraserver()) {
        LOGI("agent mode: cameraserver (global camera redirect)");
        install_camera_hook();
        return nullptr;
    }

    if (agent_is_camera_verify_app()) {
        LOGI("agent mode: camera verify app (Bp configureStreams redirect)");
        if (shadowhook_init(SHADOWHOOK_MODE_SHARED, false) != 0) {
            LOGE("shadowhook_init failed");
            return nullptr;
        }
        dlopen("libcamera_client.so", RTLD_NOW);
        dlopen("libgui.so", RTLD_NOW);
        bool cam = install_camera_hook();
        install_camera_java_hooks_async();
        install_agent_bootstrap_async();
        LOGI("agent camera hooks installed=%d (java+bootstrap)", cam ? 1 : 0);
        return nullptr;
    }

    if (shadowhook_init(SHADOWHOOK_MODE_SHARED, false) != 0) {
        LOGE("shadowhook_init failed");
        return nullptr;
    }

    if (!agent_in_app_process()) {
        LOGI("agent mode: skip (pid=%d not app/cameraserver)", getpid());
        return nullptr;
    }

    LOGI("agent mode: app (audio hooks)");
    glass::set_decision(glass::Decision::FILE);
    connect_pcm_fanout(48'000, 1);

    bool ar = glass::install_audiorecord_hook();
    bool aa = glass::install_aaudio_hook();
    bool os = glass::install_opensl_hook();
    LOGI("agent hooks: audiorecord=%d aaudio=%d opensl=%d", ar, aa, os);
    emit_mic_open_once();
    return nullptr;
}

} // namespace

__attribute__((constructor)) static void agent_on_load() {
    bool expected = false;
    if (!g_started.compare_exchange_strong(expected, true)) return;
    LOGI("libagent.so loaded pid=%d", getpid());
    pthread_t t;
    pthread_create(&t, nullptr, agent_thread, nullptr);
    pthread_detach(t);
}

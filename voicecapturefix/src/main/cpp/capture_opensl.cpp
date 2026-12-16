#include "capture_opensl.h"

#include <SLES/OpenSLES.h>
#include <SLES/OpenSLES_Android.h>
#include <SLES/OpenSLES_AndroidConfiguration.h>
#include <android/log.h>
#include <dlfcn.h>
#include <pthread.h>
#include <shadowhook.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <atomic>
#include <cstdlib>
#include <cstring>
#include <mutex>

#define LOG_TAG "VoiceCaptureFix-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/*
 * OpenSL ES hooks (used by Oboe's OpenSL fallback inside libwhatsapp.so).
 *
 * Strategy:
 *  - inline-hook the exported slCreateEngine in libOpenSLES.so via shadowhook
 *    (same mechanism as the AAudio hooks). An inline hook patches the callee,
 *    so it does not matter when / how libwhatsapp.so is dlopen'ed later or
 *    whether it resolves slCreateEngine through PLT or dlsym.
 *  - OpenSL interfaces are "pointer to vtable pointer". The vtable pointer
 *    itself lives inside the heap-allocated object (writable), while the
 *    vtable lives in libOpenSLES .rodata. We never touch the original table:
 *    we copy it once into our own writable table, override some slots, and
 *    swap the per-object vtable pointer to our copy.
 *  - Chain: engine object GetInterface(SL_IID_ENGINE) -> wrap engine itf
 *    CreateAudioPlayer / CreateAudioRecorder -> wrap the created object's
 *    GetInterface -> on SL_IID_ANDROIDCONFIGURATION wrap SetConfiguration.
 *    Oboe calls SetConfiguration before Realize, which is where we rewrite.
 */

namespace {

using create_engine_fn = SLresult (*)(SLObjectItf*, SLuint32, const SLEngineOption*,
                                      SLuint32, const SLInterfaceID*, const SLboolean*);

create_engine_fn g_orig_slCreateEngine = nullptr;
void* g_stub_slCreateEngine = nullptr;
std::atomic<bool> g_installed{false};

std::mutex g_mu;

// Object vtable (shared by all objects in Android's libOpenSLES).
const SLObjectItf_* g_orig_obj_vt = nullptr;
SLObjectItf_ g_obj_vt;
// Engine itf vtable.
const SLEngineItf_* g_orig_eng_vt = nullptr;
SLEngineItf_ g_eng_vt;
// Android configuration itf vtable.
const SLAndroidConfigurationItf_* g_orig_cfg_vt = nullptr;
SLAndroidConfigurationItf_ g_cfg_vt;

std::atomic<int> g_hits_stream{0};
std::atomic<int> g_hits_preset{0};

bool iid_eq(SLInterfaceID a, SLInterfaceID b) {
    if (a == b) return true;
    if (a == nullptr || b == nullptr) return false;
    return memcmp(a, b, sizeof(*a)) == 0;
}

// ---- SetConfiguration ----------------------------------------------------
SLresult my_SetConfiguration(SLAndroidConfigurationItf self, const SLchar* key,
                             const void* value, SLuint32 size) {
    const char* k = reinterpret_cast<const char*>(key);
    if (k != nullptr && value != nullptr && size >= sizeof(SLint32)) {
        if (strcmp(k, reinterpret_cast<const char*>(SL_ANDROID_KEY_STREAM_TYPE)) == 0) {
            SLint32 v = *static_cast<const SLint32*>(value);
            if (v == SL_ANDROID_STREAM_VOICE) {
                SLint32 nv = SL_ANDROID_STREAM_MEDIA;
                g_hits_stream++;
                LOGI("OpenSL stream type %d -> %d", (int)v, (int)nv);
                return g_orig_cfg_vt->SetConfiguration(self, key, &nv, sizeof(nv));
            }
            LOGI("OpenSL stream type %d (pass)", (int)v);
        } else if (strcmp(k, reinterpret_cast<const char*>(SL_ANDROID_KEY_RECORDING_PRESET)) == 0) {
            SLuint32 v = *static_cast<const SLuint32*>(value);
            if (v == SL_ANDROID_RECORDING_PRESET_VOICE_COMMUNICATION) {
                SLuint32 nv = SL_ANDROID_RECORDING_PRESET_GENERIC;
                g_hits_preset++;
                LOGI("OpenSL record preset %u -> %u", (unsigned)v, (unsigned)nv);
                return g_orig_cfg_vt->SetConfiguration(self, key, &nv, sizeof(nv));
            }
            LOGI("OpenSL record preset %u (pass)", (unsigned)v);
        } else {
            LOGI("OpenSL SetConfiguration key=%s value=%d size=%u (pass)", k,
                 (int)*static_cast<const SLint32*>(value), (unsigned)size);
        }
    } else {
        LOGI("OpenSL SetConfiguration key=%s size=%u (pass)", k ? k : "(null)", (unsigned)size);
    }
    return g_orig_cfg_vt->SetConfiguration(self, key, value, size);
}

void wrap_config_itf(void* itf) {
    if (itf == nullptr) return;
    auto slot = reinterpret_cast<const SLAndroidConfigurationItf_**>(itf);
    std::lock_guard<std::mutex> lk(g_mu);
    const SLAndroidConfigurationItf_* cur = *slot;
    if (cur == &g_cfg_vt) return;
    if (g_orig_cfg_vt == nullptr) {
        g_orig_cfg_vt = cur;
        g_cfg_vt = *cur;
        g_cfg_vt.SetConfiguration = my_SetConfiguration;
        LOGI("OpenSL AndroidConfiguration vtable wrapped (SetConfiguration)");
    } else if (g_orig_cfg_vt != cur) {
        LOGW("OpenSL AndroidConfiguration: unexpected vtable %p (have %p), skipped", cur, g_orig_cfg_vt);
        return;
    }
    *slot = &g_cfg_vt;
}

// ---- Object GetInterface -------------------------------------------------
void wrap_engine_itf(void* itf);

SLresult my_GetInterface(SLObjectItf self, const SLInterfaceID iid, void* pInterface) {
    SLresult r = g_orig_obj_vt->GetInterface(self, iid, pInterface);
    if (r != SL_RESULT_SUCCESS || pInterface == nullptr) return r;
    void* itf = *static_cast<void**>(pInterface);
    if (iid_eq(iid, SL_IID_ENGINE)) {
        wrap_engine_itf(itf);
    } else if (iid_eq(iid, SL_IID_ANDROIDCONFIGURATION)) {
        wrap_config_itf(itf);
    }
    return r;
}

void wrap_object(SLObjectItf obj, const char* what) {
    if (obj == nullptr) return;
    auto slot = reinterpret_cast<const SLObjectItf_**>(const_cast<SLObjectItf_ const**>(obj));
    std::lock_guard<std::mutex> lk(g_mu);
    const SLObjectItf_* cur = *slot;
    if (cur == &g_obj_vt) return;
    if (g_orig_obj_vt == nullptr) {
        g_orig_obj_vt = cur;
        g_obj_vt = *cur;
        g_obj_vt.GetInterface = my_GetInterface;
        LOGI("OpenSL object vtable wrapped (GetInterface)");
    } else if (g_orig_obj_vt != cur) {
        LOGW("OpenSL %s object: unexpected vtable %p (have %p), skipped", what, cur, g_orig_obj_vt);
        return;
    }
    *slot = &g_obj_vt;
}

// ---- Engine CreateAudioPlayer / CreateAudioRecorder ------------------------
SLresult my_CreateAudioPlayer(SLEngineItf self, SLObjectItf* pPlayer, SLDataSource* src,
                              SLDataSink* snk, SLuint32 n, const SLInterfaceID* ids,
                              const SLboolean* req) {
    SLresult r = g_orig_eng_vt->CreateAudioPlayer(self, pPlayer, src, snk, n, ids, req);
    LOGI("OpenSL CreateAudioPlayer r=%u", (unsigned)r);
    if (r == SL_RESULT_SUCCESS && pPlayer) wrap_object(*pPlayer, "player");
    return r;
}

SLresult my_CreateAudioRecorder(SLEngineItf self, SLObjectItf* pRecorder, SLDataSource* src,
                                SLDataSink* snk, SLuint32 n, const SLInterfaceID* ids,
                                const SLboolean* req) {
    SLresult r = g_orig_eng_vt->CreateAudioRecorder(self, pRecorder, src, snk, n, ids, req);
    LOGI("OpenSL CreateAudioRecorder r=%u", (unsigned)r);
    if (r == SL_RESULT_SUCCESS && pRecorder) wrap_object(*pRecorder, "recorder");
    return r;
}

void wrap_engine_itf(void* itf) {
    if (itf == nullptr) return;
    auto slot = reinterpret_cast<const SLEngineItf_**>(itf);
    std::lock_guard<std::mutex> lk(g_mu);
    const SLEngineItf_* cur = *slot;
    if (cur == &g_eng_vt) return;
    if (g_orig_eng_vt == nullptr) {
        g_orig_eng_vt = cur;
        g_eng_vt = *cur;
        g_eng_vt.CreateAudioPlayer = my_CreateAudioPlayer;
        g_eng_vt.CreateAudioRecorder = my_CreateAudioRecorder;
        LOGI("OpenSL engine vtable wrapped (CreateAudioPlayer/CreateAudioRecorder)");
    } else if (g_orig_eng_vt != cur) {
        LOGW("OpenSL engine itf: unexpected vtable %p (have %p), skipped", cur, g_orig_eng_vt);
        return;
    }
    *slot = &g_eng_vt;
}

// ---- slCreateEngine --------------------------------------------------------
SLresult my_slCreateEngine(SLObjectItf* pEngine, SLuint32 numOptions,
                           const SLEngineOption* opts, SLuint32 numItf,
                           const SLInterfaceID* ids, const SLboolean* req) {
    SLresult r = g_orig_slCreateEngine(pEngine, numOptions, opts, numItf, ids, req);
    LOGI("OpenSL slCreateEngine intercepted r=%u", (unsigned)r);
    if (r == SL_RESULT_SUCCESS && pEngine) wrap_object(*pEngine, "engine");
    return r;
}

// ---- optional self test (debug.vcf.opensl_selftest=1) ----------------------
void* selftest_thread(void*) {
    sleep(3);
    LOGI("OpenSL selftest: start (STREAM_VOICE player + VOICE_COMMUNICATION recorder)");
    SLObjectItf engObj = nullptr;
    if (slCreateEngine(&engObj, 0, nullptr, 0, nullptr, nullptr) != SL_RESULT_SUCCESS) {
        LOGE("OpenSL selftest: slCreateEngine failed");
        return nullptr;
    }
    (*engObj)->Realize(engObj, SL_BOOLEAN_FALSE);
    SLEngineItf eng = nullptr;
    (*engObj)->GetInterface(engObj, SL_IID_ENGINE, &eng);

    SLObjectItf mix = nullptr;
    (*eng)->CreateOutputMix(eng, &mix, 0, nullptr, nullptr);
    (*mix)->Realize(mix, SL_BOOLEAN_FALSE);

    SLDataLocator_AndroidSimpleBufferQueue locBq = {SL_DATALOCATOR_ANDROIDSIMPLEBUFFERQUEUE, 2};
    SLDataFormat_PCM pcm = {SL_DATAFORMAT_PCM, 1, SL_SAMPLINGRATE_16, SL_PCMSAMPLEFORMAT_FIXED_16,
                            SL_PCMSAMPLEFORMAT_FIXED_16, SL_SPEAKER_FRONT_CENTER,
                            SL_BYTEORDER_LITTLEENDIAN};
    SLDataSource src = {&locBq, &pcm};
    SLDataLocator_OutputMix locMix = {SL_DATALOCATOR_OUTPUTMIX, mix};
    SLDataSink snk = {&locMix, nullptr};
    const SLInterfaceID ids[2] = {SL_IID_ANDROIDSIMPLEBUFFERQUEUE, SL_IID_ANDROIDCONFIGURATION};
    const SLboolean req[2] = {SL_BOOLEAN_TRUE, SL_BOOLEAN_TRUE};
    SLObjectItf player = nullptr;
    SLresult r = (*eng)->CreateAudioPlayer(eng, &player, &src, &snk, 2, ids, req);
    if (r == SL_RESULT_SUCCESS) {
        SLAndroidConfigurationItf cfg = nullptr;
        (*player)->GetInterface(player, SL_IID_ANDROIDCONFIGURATION, &cfg);
        SLint32 st = SL_ANDROID_STREAM_VOICE;
        if (cfg) (*cfg)->SetConfiguration(cfg, SL_ANDROID_KEY_STREAM_TYPE, &st, sizeof(st));
        r = (*player)->Realize(player, SL_BOOLEAN_FALSE);
        LOGI("OpenSL selftest: player realize r=%u", (unsigned)r);
        SLPlayItf play = nullptr;
        SLAndroidSimpleBufferQueueItf bq = nullptr;
        (*player)->GetInterface(player, SL_IID_PLAY, &play);
        (*player)->GetInterface(player, SL_IID_ANDROIDSIMPLEBUFFERQUEUE, &bq);
        static int16_t silence[16000 * 2];  // 2 s of silence @16k mono
        memset(silence, 0, sizeof(silence));
        if (bq) {
            for (int i = 0; i < 2; ++i) (*bq)->Enqueue(bq, silence, sizeof(silence));
        }
        if (play) (*play)->SetPlayState(play, SL_PLAYSTATE_PLAYING);
        LOGI("OpenSL selftest: playing silence for 15 s");
        sleep(15);
        if (play) (*play)->SetPlayState(play, SL_PLAYSTATE_STOPPED);
        (*player)->Destroy(player);
    } else {
        LOGE("OpenSL selftest: CreateAudioPlayer failed r=%u", (unsigned)r);
    }

    // Recorder: configure + Realize only (never starts recording).
    SLDataLocator_IODevice locDev = {SL_DATALOCATOR_IODEVICE, SL_IODEVICE_AUDIOINPUT,
                                     SL_DEFAULTDEVICEID_AUDIOINPUT, nullptr};
    SLDataSource rsrc = {&locDev, nullptr};
    SLDataSink rsnk = {&locBq, &pcm};
    SLObjectItf rec = nullptr;
    r = (*eng)->CreateAudioRecorder(eng, &rec, &rsrc, &rsnk, 2, ids, req);
    if (r == SL_RESULT_SUCCESS) {
        SLAndroidConfigurationItf cfg = nullptr;
        (*rec)->GetInterface(rec, SL_IID_ANDROIDCONFIGURATION, &cfg);
        SLuint32 preset = SL_ANDROID_RECORDING_PRESET_VOICE_COMMUNICATION;
        if (cfg) (*cfg)->SetConfiguration(cfg, SL_ANDROID_KEY_RECORDING_PRESET, &preset, sizeof(preset));
        r = (*rec)->Realize(rec, SL_BOOLEAN_FALSE);
        LOGI("OpenSL selftest: recorder realize r=%u (not started)", (unsigned)r);
        (*rec)->Destroy(rec);
    } else {
        LOGW("OpenSL selftest: CreateAudioRecorder r=%u", (unsigned)r);
    }

    (*mix)->Destroy(mix);
    (*engObj)->Destroy(engObj);
    LOGI("OpenSL selftest: done stream_hits=%d preset_hits=%d", g_hits_stream.load(), g_hits_preset.load());
    return nullptr;
}

void maybe_selftest() {
    char v[PROP_VALUE_MAX] = {0};
    if (__system_property_get("debug.vcf.opensl_selftest", v) > 0 && strcmp(v, "1") == 0) {
        pthread_t t;
        if (pthread_create(&t, nullptr, selftest_thread, nullptr) == 0) pthread_detach(t);
    }
}

}  // namespace

int voice_capture_opensl_install() {
    bool expected = false;
    if (!g_installed.compare_exchange_strong(expected, true)) return 0;

    // Make sure the library is mapped (it is also a DT_NEEDED of this lib).
    void* h = dlopen("libOpenSLES.so", RTLD_NOW);
    LOGI("OpenSL libOpenSLES.so dlopen %s", h ? "ok" : "failed");

    g_stub_slCreateEngine = shadowhook_hook_sym_name(
        "libOpenSLES.so", "slCreateEngine",
        reinterpret_cast<void*>(my_slCreateEngine),
        reinterpret_cast<void**>(&g_orig_slCreateEngine));
    if (g_stub_slCreateEngine == nullptr) {
        int err = shadowhook_get_errno();
        const char* msg = shadowhook_to_errmsg(err);
        LOGE("hook slCreateEngine failed: err=%d %s", err, msg ? msg : "?");
        g_installed.store(false);
        return -1;
    }
    int err = shadowhook_get_errno();
    LOGI("hooked slCreateEngine (errno=%d %s)", err, err == 1 ? "PENDING" : "ok");
    maybe_selftest();
    return 0;
}

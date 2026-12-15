#include "agent_camera.h"
#include "agent_art_hook.h"
#include "agent_jni.h"
#include "agent_targets.h"
#include "agent_video.h"
#include "glass_log.h"

#include <android/native_window.h>
#include <atomic>
#include <pthread.h>
#include <unistd.h>

void emit_camera_open_once();

namespace {

std::atomic<bool> g_java_hooks_installed{false};
std::atomic<bool> g_decoder_started{false};
agent_art::HookSlot g_slot_add_target{};
agent_art::HookSlot g_slot_session_list{};
agent_art::HookSlot g_slot_session_cfg{};
jobject g_dummy_surface = nullptr;

struct JniCache {
    jclass list = nullptr;
    jclass array_list = nullptr;
    jclass surface = nullptr;
    jclass session_config = nullptr;
    jclass output_config = nullptr;
    jmethodID list_size = nullptr;
    jmethodID list_get = nullptr;
    jmethodID array_list_ctor = nullptr;
    jmethodID array_list_add = nullptr;
    jmethodID sc_get_outputs = nullptr;
    jmethodID oc_get_surface = nullptr;
    jmethodID oc_ctor = nullptr;
    jmethodID sc_get_type = nullptr;
    jmethodID sc_get_exec = nullptr;
    jmethodID sc_get_cb = nullptr;
    jmethodID sc_ctor = nullptr;
    bool ready = false;
};

JniCache g_cache;

static jclass global_class(JNIEnv* env, const char* name) {
    jclass local = env->FindClass(name);
    if (!local || env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    jclass global = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    return global;
}

static bool init_jni_cache(JNIEnv* env) {
    if (g_cache.ready) return true;
    g_cache.list = global_class(env, "java/util/List");
    g_cache.array_list = global_class(env, "java/util/ArrayList");
    g_cache.surface = global_class(env, "android/view/Surface");
    g_cache.session_config = global_class(env, "android/hardware/camera2/params/SessionConfiguration");
    g_cache.output_config = global_class(env, "android/hardware/camera2/params/OutputConfiguration");
    if (!g_cache.list || !g_cache.array_list || !g_cache.surface || !g_cache.session_config ||
        !g_cache.output_config) {
        LOGW("jni cache: class lookup failed");
        return false;
    }
    g_cache.list_size = env->GetMethodID(g_cache.list, "size", "()I");
    g_cache.list_get = env->GetMethodID(g_cache.list, "get", "(I)Ljava/lang/Object;");
    g_cache.array_list_ctor = env->GetMethodID(g_cache.array_list, "<init>", "()V");
    g_cache.array_list_add = env->GetMethodID(g_cache.array_list, "add", "(Ljava/lang/Object;)Z");
    g_cache.sc_get_outputs =
        env->GetMethodID(g_cache.session_config, "getOutputConfigurations", "()Ljava/util/List;");
    g_cache.oc_get_surface = env->GetMethodID(g_cache.output_config, "getSurface", "()Landroid/view/Surface;");
    g_cache.oc_ctor = env->GetMethodID(g_cache.output_config, "<init>", "(Landroid/view/Surface;)V");
    g_cache.sc_get_type = env->GetMethodID(g_cache.session_config, "getSessionType", "()I");
    g_cache.sc_get_exec = env->GetMethodID(g_cache.session_config, "getExecutor", "()Ljava/util/concurrent/Executor;");
    g_cache.sc_get_cb = env->GetMethodID(
        g_cache.session_config, "getStateCallback", "()Landroid/hardware/camera2/CameraCaptureSession$StateCallback;");
    g_cache.sc_ctor = env->GetMethodID(
        g_cache.session_config,
        "<init>",
        "(ILjava/util/List;Ljava/util/concurrent/Executor;Landroid/hardware/camera2/CameraCaptureSession$StateCallback;)V");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("jni cache: method lookup failed");
        return false;
    }
    g_cache.ready = true;
    LOGI("jni cache ready");
    return true;
}

static jobject ensure_dummy_surface(JNIEnv* env) {
    if (g_dummy_surface) return g_dummy_surface;
    jclass st_cls = env->FindClass("android/graphics/SurfaceTexture");
    if (!st_cls) return nullptr;
    jmethodID st_ctor = env->GetMethodID(st_cls, "<init>", "(I)V");
    jobject tex = env->NewObject(st_cls, st_ctor, 15);
    jmethodID surf_ctor = env->GetMethodID(g_cache.surface, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
    jobject surf = env->NewObject(g_cache.surface, surf_ctor, tex);
    g_dummy_surface = env->NewGlobalRef(surf);
    return g_dummy_surface;
}

static bool is_dummy_surface(JNIEnv* env, jobject surface) {
    jobject dummy = ensure_dummy_surface(env);
    return dummy && env->IsSameObject(surface, dummy);
}

static bool start_decoder_for_surface(JNIEnv* env, jobject surface) {
    if (!surface || g_decoder_started.load()) return false;
    ANativeWindow* window = nullptr;
    if (!agent_jni_native_window(surface, &window) || !window) return false;
    g_decoder_started.store(true);
    LOGI("camera redirect preview→dummy (decoder on real Surface)");
    emit_camera_open_once();
    agent_video_start(window);
    return true;
}

static jobject first_surface_from_list(JNIEnv* env, jobject list) {
    if (!list || !g_cache.ready) return nullptr;
    jint n = env->CallIntMethod(list, g_cache.list_size);
    for (jint i = 0; i < n; ++i) {
        jobject item = env->CallObjectMethod(list, g_cache.list_get, i);
        if (!item) continue;
        if (env->IsInstanceOf(item, g_cache.surface)) return item;
        env->DeleteLocalRef(item);
    }
    return nullptr;
}

static jobject singleton_surface_list(JNIEnv* env, jobject surface) {
    jobject list = env->NewObject(g_cache.array_list, g_cache.array_list_ctor);
    env->CallBooleanMethod(list, g_cache.array_list_add, surface);
    return list;
}

static void JNICALL hook_add_target(JNIEnv* env, jobject thiz, jobject surface) {
    LOGI("CaptureRequest.Builder.addTarget hit surface=%p", surface);
    agent_art::call_void_instance(env, g_slot_add_target, thiz, surface, nullptr, nullptr);
}

static void JNICALL hook_create_capture_session_list(JNIEnv* env, jobject thiz, jobject outputs, jobject callback,
                                                     jobject handler) {
    LOGI("createCaptureSession(List) hit");
    jobject preview = first_surface_from_list(env, outputs);
    jobject dummy = ensure_dummy_surface(env);
    if (preview && dummy && !is_dummy_surface(env, preview)) {
        start_decoder_for_surface(env, preview);
        jobject new_outputs = singleton_surface_list(env, dummy);
        LOGI("createCaptureSession(List): preview→dummy");
        agent_art::call_void_instance(env, g_slot_session_list, thiz, new_outputs, callback, handler);
        return;
    }
    agent_art::call_void_instance(env, g_slot_session_list, thiz, outputs, callback, handler);
}

static jobject first_surface_from_session_config(JNIEnv* env, jobject session_cfg) {
    if (!session_cfg || !g_cache.ready) return nullptr;
    jobject cfgs = env->CallObjectMethod(session_cfg, g_cache.sc_get_outputs);
    if (!cfgs) return nullptr;
    jobject oc = env->CallObjectMethod(cfgs, g_cache.list_get, 0);
    if (!oc) return nullptr;
    return env->CallObjectMethod(oc, g_cache.oc_get_surface);
}

static jobject replace_session_config_outputs(JNIEnv* env, jobject session_cfg, jobject dummy_surface) {
    jobject oc = env->NewObject(g_cache.output_config, g_cache.oc_ctor, dummy_surface);
    jobject list = singleton_surface_list(env, oc);
    jint type = env->CallIntMethod(session_cfg, g_cache.sc_get_type);
    jobject exec = env->CallObjectMethod(session_cfg, g_cache.sc_get_exec);
    jobject cb = env->CallObjectMethod(session_cfg, g_cache.sc_get_cb);
    return env->NewObject(g_cache.session_config, g_cache.sc_ctor, type, list, exec, cb);
}

static void JNICALL hook_create_capture_session_cfg(JNIEnv* env, jobject thiz, jobject session_cfg) {
    LOGI("createCaptureSession(SessionConfiguration) hit");
    jobject preview = first_surface_from_session_config(env, session_cfg);
    jobject dummy = ensure_dummy_surface(env);
    if (preview && dummy && !is_dummy_surface(env, preview)) {
        start_decoder_for_surface(env, preview);
        jobject new_cfg = replace_session_config_outputs(env, session_cfg, dummy);
        LOGI("createCaptureSession(SessionConfiguration): preview→dummy");
        agent_art::call_void_instance(env, g_slot_session_cfg, thiz, new_cfg, nullptr, nullptr);
        return;
    }
    agent_art::call_void_instance(env, g_slot_session_cfg, thiz, session_cfg, nullptr, nullptr);
}

static bool hook_framework_method(JNIEnv* env, const char* cls_name, const char* name, const char* sig, void* hook,
                                  agent_art::HookSlot* slot) {
    jclass clazz = env->FindClass(cls_name);
    if (!clazz || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("framework hook: class missing %s", cls_name);
        return false;
    }
    bool ok = agent_art::hook_java_method(env, clazz, name, sig, hook, slot, false, true);
    env->DeleteLocalRef(clazz);
    return ok;
}

static void* java_hook_thread(void*) {
    LOGI("camera framework hook thread started");
    usleep(3'000'000);
    for (int i = 0; i < 400; ++i) {
        if (!agent_jni_ready()) {
            usleep(50'000);
            continue;
        }
        JNIEnv* env = agent_jni_env();
        if (!env) {
            usleep(50'000);
            continue;
        }
        if (g_java_hooks_installed.exchange(true)) return nullptr;

        if (!init_jni_cache(env)) {
            g_java_hooks_installed.store(false);
            LOGW("framework hooks: jni cache failed");
            return nullptr;
        }
        ensure_dummy_surface(env);

        if (!agent_art::discover_layout(env)) {
            g_java_hooks_installed.store(false);
            LOGW("framework hooks: art layout failed");
            return nullptr;
        }

        int ok = 0;
        if (hook_framework_method(env, "android/hardware/camera2/impl/CameraDeviceImpl", "createCaptureSession",
                                  "(Ljava/util/List;Landroid/hardware/camera2/CameraCaptureSession$StateCallback;Landroid/os/Handler;)V",
                                  reinterpret_cast<void*>(hook_create_capture_session_list), &g_slot_session_list)) {
            ++ok;
        }
        if (hook_framework_method(env, "android/hardware/camera2/impl/CameraDeviceImpl", "createCaptureSession",
                                  "(Landroid/hardware/camera2/params/SessionConfiguration;)V",
                                  reinterpret_cast<void*>(hook_create_capture_session_cfg), &g_slot_session_cfg)) {
            ++ok;
        }
        if (hook_framework_method(env, "android/hardware/camera2/CaptureRequest$Builder", "addTarget",
                                  "(Landroid/view/Surface;)V", reinterpret_cast<void*>(hook_add_target),
                                  &g_slot_add_target)) {
            ++ok;
        }

        LOGI("framework camera hooks installed count=%d (replacement trampoline + jni bridge)", ok);
        if (ok == 0) g_java_hooks_installed.store(false);
        return nullptr;
    }
    LOGW("framework hooks: JNI not ready");
    return nullptr;
}

} // namespace

void install_camera_java_hooks_async() {
    if (agent_in_cameraserver()) return;
    pthread_t t;
    pthread_create(&t, nullptr, java_hook_thread, nullptr);
    pthread_detach(t);
}

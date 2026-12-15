#include "agent_jni.h"
#include "glass_log.h"

#include <android/native_window_jni.h>
#include <atomic>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>

using GetCreatedJavaVMsFn = jint (*)(JavaVM**, jsize, jsize*);

static JavaVM* g_vm = nullptr;
static pthread_mutex_t g_jni_mu = PTHREAD_MUTEX_INITIALIZER;
static jobject g_dummy_surface = nullptr;

static GetCreatedJavaVMsFn resolve_get_created_vms() {
    static GetCreatedJavaVMsFn fn = nullptr;
    static bool tried = false;
    if (tried) return fn;
    tried = true;
    const char* libs[] = {"libnativehelper.so", "libart.so"};
    for (const char* name : libs) {
        void* handle = dlopen(name, RTLD_NOW | RTLD_NOLOAD);
        if (!handle) handle = dlopen(name, RTLD_NOW);
        if (!handle) continue;
        fn = reinterpret_cast<GetCreatedJavaVMsFn>(dlsym(handle, "JNI_GetCreatedJavaVMs"));
        if (fn) break;
    }
    return fn;
}

bool agent_jni_ready() {
    if (g_vm) return true;
    auto get_vms = resolve_get_created_vms();
    if (!get_vms) return false;
    JavaVM* vms[1];
    jsize n = 0;
    if (get_vms(vms, 1, &n) != JNI_OK || n == 0) return false;
    g_vm = vms[0];
    return true;
}

JNIEnv* agent_jni_env() {
    if (!agent_jni_ready() || !g_vm) return nullptr;
    JNIEnv* env = nullptr;
    jint st = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (st == JNI_OK) return env;
    if (st == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        return env;
    }
    return nullptr;
}

static jobject ensure_dummy_java_surface(JNIEnv* env) {
    if (g_dummy_surface) return g_dummy_surface;
    jclass st_cls = env->FindClass("android/graphics/SurfaceTexture");
    if (!st_cls) return nullptr;
    jmethodID st_ctor = env->GetMethodID(st_cls, "<init>", "(I)V");
    jobject tex = env->NewObject(st_cls, st_ctor, 15);
    if (!tex) return nullptr;
    jclass surf_cls = env->FindClass("android/view/Surface");
    if (!surf_cls) return nullptr;
    jmethodID surf_ctor = env->GetMethodID(surf_cls, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
    jobject surf = env->NewObject(surf_cls, surf_ctor, tex);
    if (!surf) return nullptr;
    g_dummy_surface = env->NewGlobalRef(surf);
    return g_dummy_surface;
}

bool agent_jni_dummy_view_surface(void* out_view_surface_16) {
    if (!out_view_surface_16) return false;
    JNIEnv* env = agent_jni_env();
    if (!env) return false;
    pthread_mutex_lock(&g_jni_mu);
    jobject jsurf = ensure_dummy_java_surface(env);
    if (!jsurf) {
        pthread_mutex_unlock(&g_jni_mu);
        return false;
    }
    using GetSurfaceFn = void (*)(JNIEnv*, jobject, void*);
    using FromSurfaceFn = void (*)(void*, const void*);
    static GetSurfaceFn get_surface = nullptr;
    static FromSurfaceFn from_surface = nullptr;
    if (!get_surface) {
        get_surface = reinterpret_cast<GetSurfaceFn>(dlsym(
            RTLD_DEFAULT, "_ZN7android31android_view_Surface_getSurfaceEP7_JNIEnvP8_jobject"));
    }
    if (!from_surface) {
        from_surface = reinterpret_cast<FromSurfaceFn>(dlsym(
            RTLD_DEFAULT, "_ZN7android4view7Surface11fromSurfaceERKNS_2spINS_7SurfaceEEE"));
    }
    if (!get_surface || !from_surface) {
        LOGW("view::Surface helpers missing");
        pthread_mutex_unlock(&g_jni_mu);
        return false;
    }
    alignas(16) uint8_t sp_storage[32] = {};
    get_surface(env, jsurf, sp_storage);
    from_surface(out_view_surface_16, sp_storage);
    pthread_mutex_unlock(&g_jni_mu);
    return true;
}

bool agent_jni_java_surface_from_view(const void* view_surface_16, jobject* out_surface) {
    if (!view_surface_16 || !out_surface) return false;
    JNIEnv* env = agent_jni_env();
    if (!env) return false;
    using ToSurfaceFn = void (*)(const void*, void*, bool);
    using CreateFromSurfaceFn = jobject (*)(JNIEnv*, const void*);
    static ToSurfaceFn to_surface = reinterpret_cast<ToSurfaceFn>(dlsym(
        RTLD_DEFAULT, "_ZNK7android4view7Surface9toSurfaceEb"));
    static CreateFromSurfaceFn create_from = reinterpret_cast<CreateFromSurfaceFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android38android_view_Surface_createFromSurfaceEP7_JNIEnvRKNS_2spINS_7SurfaceEEE"));
    if (!to_surface || !create_from) {
        LOGW("Surface conversion symbols missing");
        return false;
    }
    alignas(16) uint8_t sp_storage[32] = {};
    to_surface(view_surface_16, sp_storage, false);
    jobject local = create_from(env, sp_storage);
    if (!local) return false;
    *out_surface = local;
    return true;
}

bool agent_jni_native_window(jobject surface, ANativeWindow** out_window) {
    if (!surface || !out_window) return false;
    JNIEnv* env = agent_jni_env();
    if (!env) return false;
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) return false;
    *out_window = win;
    ANativeWindow_acquire(win);
    return true;
}

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

#include "agent_jni.h"
#include "glass_log.h"

#include <pthread.h>
#include <unistd.h>

namespace {

static const char* kBootstrapDex = "/data/local/tmp/scrcpy-plugin/agent-bootstrap.dex";
static const char* kOptDir = "/data/local/tmp/scrcpy-plugin/opt";
static const char* kNativeLibDir = "/data/local/tmp/scrcpy-plugin";

bool load_bootstrap(JNIEnv* env, jobject app) {
    jclass app_cls = env->GetObjectClass(app);
    jmethodID get_cl = env->GetMethodID(app_cls, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject parent = env->CallObjectMethod(app, get_cl);

    jclass loader_cls = env->FindClass("dalvik/system/DexClassLoader");
    if (!loader_cls || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("bootstrap: DexClassLoader missing");
        return false;
    }
    jmethodID loader_ctor = env->GetMethodID(
        loader_cls, "<init>", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;)V");
    jstring dex_path = env->NewStringUTF(kBootstrapDex);
    jstring opt_dir = env->NewStringUTF(kOptDir);
    jstring lib_dir = env->NewStringUTF(kNativeLibDir);
    jobject loader = env->NewObject(loader_cls, loader_ctor, dex_path, opt_dir, lib_dir, parent);
    if (!loader || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("bootstrap: DexClassLoader ctor failed");
        return false;
    }

    jmethodID load_lib = env->GetStaticMethodID(
        env->FindClass("java/lang/System"), "loadLibrary", "(Ljava/lang/String;Ljava/lang/ClassLoader;)V");
    if (load_lib && !env->ExceptionCheck()) {
        jstring pine = env->NewStringUTF("pine");
        env->CallStaticVoidMethod(env->FindClass("java/lang/System"), load_lib, pine, loader);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            LOGW("bootstrap: System.loadLibrary(pine) failed");
        }
    } else {
        env->ExceptionClear();
    }

    jmethodID load_class = env->GetMethodID(loader_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring entry_name = env->NewStringUTF("io.mo.scrcpy_plugin.agent.AgentEntry");
    jobject entry_cls = env->CallObjectMethod(loader, load_class, entry_name);
    if (!entry_cls || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("bootstrap: AgentEntry class load failed");
        return false;
    }

    jclass entry = static_cast<jclass>(entry_cls);
    jmethodID install = env->GetStaticMethodID(entry, "install", "(Landroid/content/Context;)V");
    if (!install || env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("bootstrap: AgentEntry.install missing");
        return false;
    }
    env->CallStaticVoidMethod(entry, install, app);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        LOGW("bootstrap: AgentEntry.install threw");
        return false;
    }
    LOGI("bootstrap: AgentEntry.install ok");
    return true;
}

void* bootstrap_thread(void*) {
    // wrap.sh LD_PRELOAD runs before RuntimeInit / zygote preload finish.
    // JNI FindClass aborts until the system ClassLoader exists.
    usleep(3'000'000);
    for (int i = 0; i < 600; ++i) {
        if (!agent_jni_ready()) {
            usleep(50'000);
            continue;
        }
        JNIEnv* env = agent_jni_env();
        if (!env) {
            usleep(50'000);
            continue;
        }
        jclass at_cls = env->FindClass("android/app/ActivityThread");
        if (!at_cls || env->ExceptionCheck()) {
            env->ExceptionClear();
            usleep(50'000);
            continue;
        }
        jmethodID current_app =
            env->GetStaticMethodID(at_cls, "currentApplication", "()Landroid/app/Application;");
        if (!current_app || env->ExceptionCheck()) {
            env->ExceptionClear();
            usleep(50'000);
            continue;
        }
        jobject app = env->CallStaticObjectMethod(at_cls, current_app);
        if (!app || env->ExceptionCheck()) {
            env->ExceptionClear();
            usleep(50'000);
            continue;
        }
        if (load_bootstrap(env, app)) return nullptr;
        LOGW("bootstrap: load failed after Application ready");
        return nullptr;
    }
    LOGW("bootstrap: timed out waiting for Application");
    return nullptr;
}

} // namespace

void install_agent_bootstrap_async() {
    pthread_t t;
    pthread_create(&t, nullptr, bootstrap_thread, nullptr);
    pthread_detach(t);
}

#pragma once

#include <jni.h>

namespace agent_art {

bool discover_layout(JNIEnv* env);

struct HookSlot {
    jmethodID original_id = nullptr;
    uint8_t* live_art = nullptr;
    uint8_t* backup_art = nullptr;
    void* native_hook = nullptr;
    void* origin_quick = nullptr;
    void* trampoline = nullptr;
    void* inline_stub = nullptr;
    void* inline_proxy = nullptr;
    void* oat_entry = nullptr;
    size_t quick_offset = 0;
    bool rewrite_flags = false;
    bool use_replacement = true;
};

void prepare_jni_bridge(HookSlot* slot);
void* jni_bridge_entry();

/** Patch a Java method. use_replacement=true installs a quick-entry trampoline (bootclasspath-safe). */
bool hook_java_method(JNIEnv* env, jclass clazz, const char* name, const char* sig, void* native_hook,
                      HookSlot* slot, bool rewrite_flags = false, bool use_replacement = true);

void call_void_instance(JNIEnv* env, const HookSlot& slot, jobject thiz, jobject a1, jobject a2, jobject a3);

} // namespace agent_art

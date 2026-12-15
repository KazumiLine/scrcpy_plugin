#pragma once

#include <jni.h>

struct ANativeWindow;

bool agent_jni_ready();
JNIEnv* agent_jni_env();

/** Fill view::Surface storage (16-byte sp<> on arm64) with a dummy consumer surface. */
bool agent_jni_dummy_view_surface(void* out_view_surface_16);

/** jobject preview Surface from view::Surface storage. */
bool agent_jni_java_surface_from_view(const void* view_surface_16, jobject* out_surface);

bool agent_jni_native_window(jobject surface, ANativeWindow** out_window);

#pragma once

#include <android/native_window.h>

/** view::Surface storage (16 bytes on arm64) → ANativeWindow*, no JNI. */
ANativeWindow* agent_native_window_from_view(const void* view_surface_16);

/** Fill view::Surface storage with a headless BufferQueue consumer. */
bool agent_native_dummy_view_surface(void* out_view_surface_16);

#pragma once

#include <jni.h>

namespace agent_art {

/** Resolve art_quick_generic_jni_trampoline via a registered native probe method. */
struct ProbeArtLayout {
    size_t native_data_offset = 0;
    size_t native_quick_offset = 0;
};

void* discover_jni_bridge_via_probe(JNIEnv* env, ProbeArtLayout* out_layout = nullptr);

} // namespace agent_art

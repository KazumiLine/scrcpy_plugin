#pragma once

#include <cstddef>
#include <cstdint>

namespace agent_art {

struct HookSlot;

/** Patch slot ArtMethod and tail-call art_quick_generic_jni_trampoline (proper JNI frame). */
void prepare_jni_bridge(HookSlot* slot);
void* jni_bridge_entry();

/** ARM64 quick-entry replacement trampoline (one per hooked method). */
bool init_trampoline_runtime();
void* install_quick_trampoline(HookSlot* slot, uint8_t* target_art, void* origin_quick);

} // namespace agent_art

#pragma once

#include <cstddef>
#include <cstdint>

/** ARM64 inline hook using trampolines in libagent .text (no anon execmem). */
bool direct_hook_arm64(void* target, void* replacement, void** original);
/** Skip first N trampoline slots (e.g. injector already uses slot 0). */
void direct_hook_reserve_stubs(size_t used);

#pragma once

#include "agent_art_hook.h"

namespace agent_art {

/** Poll hooked ArtMethods; inline-hook oat code when resolution replaces our trampoline. */
void start_inline_watch();

void register_inline_slot(HookSlot* slot);

} // namespace agent_art

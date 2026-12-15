#pragma once

#include <stdint.h>
#include <sys/types.h>

bool injector_install_camera_hooks(pid_t pid, uintptr_t agent_handle,
                                   uintptr_t (*remote_dlsym)(pid_t, uintptr_t, const char*));

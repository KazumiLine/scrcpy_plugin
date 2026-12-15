#include "agent_targets.h"

#include <cstring>
#include <fcntl.h>
#include <unistd.h>

namespace {

bool read_cmdline(char* out, size_t cap) {
    if (!out || cap == 0) return false;
    int fd = ::open("/proc/self/cmdline", O_RDONLY);
    if (fd < 0) return false;
    ssize_t n = ::read(fd, out, cap - 1);
    ::close(fd);
    if (n <= 0) return false;
    out[n] = '\0';
    return true;
}

} // namespace

bool agent_in_cameraserver() {
    char cmdline[256] = {};
    if (!read_cmdline(cmdline, sizeof(cmdline))) return false;
    return ::strcmp(cmdline, "cameraserver") == 0 ||
           ::strstr(cmdline, "/cameraserver") != nullptr;
}

bool agent_is_camera_verify_app() {
    char cmdline[256] = {};
    if (!read_cmdline(cmdline, sizeof(cmdline))) return false;
    return ::strstr(cmdline, "cameradetector") != nullptr;
}

bool agent_in_app_process() {
    char cmdline[256] = {};
    if (!read_cmdline(cmdline, sizeof(cmdline))) return false;
    if (agent_in_cameraserver()) return false;
    if (::strstr(cmdline, "app_process") != nullptr) return false;
    if (::strstr(cmdline, "scrcpy_plugin.runtime") != nullptr) return false;
    return cmdline[0] != '\0';
}

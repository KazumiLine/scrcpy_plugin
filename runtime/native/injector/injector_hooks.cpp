// Install ARM64 hooks in a ptrace-attached tracee (root bypasses target mprotect).
#include "injector_hooks.h"

#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <inttypes.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ptrace.h>
#include <unistd.h>

#define LOG_TAG "GlassMic-Inject"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr size_t kPatchBytes = 16;
constexpr uint32_t kAbsJumpInsn0 = 0x58000051u;

bool is_abs_jump_head(const uint8_t* bytes) {
    uint32_t w = 0;
    memcpy(&w, bytes, sizeof(w));
    return w == kAbsJumpInsn0;
}

uintptr_t module_base(pid_t pid, const char* needle) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "r");
    if (!f) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f)) {
        if (!strstr(line, needle)) continue;
        if (sscanf(line, "%" SCNxPTR, &base) == 1) break;
    }
    fclose(f);
    return base;
}

uintptr_t module_exec_base(pid_t pid, const char* needle) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "r");
    if (!f) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f)) {
        if (!strstr(line, needle)) continue;
        if (!strstr(line, "r-xp") && !strstr(line, "r-x")) continue;
        if (sscanf(line, "%" SCNxPTR, &base) == 1) break;
    }
    fclose(f);
    return base;
}

void* resolve_remote(pid_t pid, const char* lib, const char* sym) {
    uintptr_t rbase = module_base(pid, lib);
    void* handle = dlopen(lib, RTLD_NOW | RTLD_NOLOAD);
    if (!handle) handle = dlopen(lib, RTLD_NOW);
    if (!handle) {
        LOGE("local dlopen %s failed: %s", lib, dlerror());
        return nullptr;
    }
    uintptr_t lbase = module_base(getpid(), lib);
    if (!rbase || !lbase) {
        LOGE("module base missing %s remote=%" PRIxPTR " local=%" PRIxPTR, lib, rbase, lbase);
        return nullptr;
    }
    void* local = dlsym(handle, sym);
    if (!local) {
        LOGE("dlsym %s in %s failed", sym, lib);
        return nullptr;
    }
    return reinterpret_cast<void*>(rbase + (reinterpret_cast<uintptr_t>(local) - lbase));
}

void* resolve_remote_binary(pid_t pid, const char* binary_path, const char* sym) {
    uintptr_t rbase = module_exec_base(pid, binary_path);
    void* handle = dlopen(binary_path, RTLD_NOW | RTLD_NOLOAD);
    if (!handle) handle = dlopen(binary_path, RTLD_NOW);
    if (!handle) {
        LOGE("local dlopen %s failed: %s", binary_path, dlerror());
        return nullptr;
    }
    uintptr_t lbase = module_exec_base(getpid(), binary_path);
    if (!rbase || !lbase) {
        LOGE("binary base missing %s remote=%" PRIxPTR " local=%" PRIxPTR, binary_path, rbase, lbase);
        return nullptr;
    }
    void* local = dlsym(handle, sym);
    if (!local) return nullptr;
    return reinterpret_cast<void*>(rbase + (reinterpret_cast<uintptr_t>(local) - lbase));
}

void write_abs_jump(void* at, void* dest) {
    uint32_t insn[4] = {
        0x58000051u,
        0xD61F0220u,
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) & 0xFFFFFFFFu),
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) >> 32),
    };
    memcpy(at, insn, sizeof(insn));
}

bool poke_remote(pid_t pid, uintptr_t addr, const void* data, size_t len) {
    const auto* src = static_cast<const uint8_t*>(data);
    size_t off = 0;
    while (off < len) {
        long word = 0;
        size_t chunk = len - off;
        if (chunk > sizeof(word)) chunk = sizeof(word);
        memcpy(&word, src + off, chunk);
        if (ptrace(PTRACE_POKEDATA, pid, reinterpret_cast<void*>(addr + off), word) != 0) {
            LOGE("poke @%" PRIxPTR ": %s", addr + off, strerror(errno));
            return false;
        }
        off += chunk;
    }
    return true;
}

bool peek_remote(pid_t pid, uintptr_t addr, void* out, size_t len) {
    auto* dst = static_cast<uint8_t*>(out);
    size_t off = 0;
    while (off < len) {
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(addr + off), nullptr);
        if (word == -1 && errno != 0) {
            LOGE("peek @%" PRIxPTR ": %s", addr + off, strerror(errno));
            return false;
        }
        size_t chunk = len - off;
        if (chunk > sizeof(word)) chunk = sizeof(word);
        memcpy(dst + off, &word, chunk);
        off += chunk;
    }
    return true;
}

bool install_abs_jump_hook(pid_t pid, uintptr_t target, uintptr_t hook, uintptr_t stub,
                           uintptr_t orig_bytes) {
    uint8_t backup[kPatchBytes];
    if (!peek_remote(pid, target, backup, kPatchBytes)) return false;

    if (is_abs_jump_head(backup)) {
        LOGI("ptrace hook: target=%" PRIxPTR " already patched, skip rewrite", target);
        return true;
    }

    if (orig_bytes && !poke_remote(pid, orig_bytes, backup, kPatchBytes)) return false;

    uint8_t tramp[kPatchBytes + 16];
    memcpy(tramp, backup, kPatchBytes);
    write_abs_jump(tramp + kPatchBytes, reinterpret_cast<void*>(target + kPatchBytes));
    if (!poke_remote(pid, stub, tramp, sizeof(tramp))) return false;

    uint8_t patch[kPatchBytes];
    write_abs_jump(patch, reinterpret_cast<void*>(hook));
    if (!poke_remote(pid, target, patch, sizeof(patch))) return false;

    LOGI("ptrace hook target=%" PRIxPTR " hook=%" PRIxPTR " stub=%" PRIxPTR, target, hook, stub);
    return true;
}

} // namespace

bool injector_install_camera_hooks(pid_t pid, uintptr_t agent_handle,
                                   uintptr_t (*remote_dlsym_fn)(pid_t, uintptr_t, const char*)) {
    static const char* kOnTransact =
        "_ZN7android8hardware7camera218BnCameraDeviceUser10onTransactEjRKNS_6ParcelEPS3_j";

    uintptr_t target = reinterpret_cast<uintptr_t>(
        resolve_remote(pid, "libcamera_client.so", kOnTransact));
    uintptr_t hook = remote_dlsym_fn(pid, agent_handle, "agent_export_on_transact");
    uintptr_t stub = remote_dlsym_fn(pid, agent_handle, "hook_trampoline_pool");
    uintptr_t orig_bytes = remote_dlsym_fn(pid, agent_handle, "hook_orig_bytes");

    if (!target || !hook || !stub) {
        LOGE("hook resolve failed target=%" PRIxPTR " hook=%" PRIxPTR " stub=%" PRIxPTR, target, hook,
             stub);
        return false;
    }

    return install_abs_jump_hook(pid, target, hook, stub, orig_bytes);
}

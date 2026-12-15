// ptrace + remote dlopen injector (arm64). Run as root from runtime server.
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <inttypes.h>
#include <linux/elf.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>
#include <asm/ptrace.h>

#include "injector_hooks.h"

#define LOG_TAG "GlassMic-Inject"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#if !defined(__aarch64__)
#error "injector supports arm64 only"
#endif

static bool get_regs(pid_t pid, user_pt_regs* out) {
    struct iovec iov = {out, sizeof(*out)};
    if (ptrace(PTRACE_GETREGSET, pid, reinterpret_cast<void*>(NT_PRSTATUS), &iov) != 0) {
        LOGE("GETREGSET failed: %s", strerror(errno));
        return false;
    }
    return true;
}

static bool set_regs(pid_t pid, const user_pt_regs* regs) {
    struct iovec iov = {const_cast<user_pt_regs*>(regs), sizeof(*regs)};
    if (ptrace(PTRACE_SETREGSET, pid, reinterpret_cast<void*>(NT_PRSTATUS), &iov) != 0) {
        LOGE("SETREGSET failed: %s", strerror(errno));
        return false;
    }
    return true;
}

static uintptr_t module_base(pid_t pid, const char* needle) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "r");
    if (!f) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f)) {
        if (!strstr(line, needle)) continue;
        uintptr_t lo = 0;
        if (sscanf(line, "%" SCNxPTR, &lo) == 1) {
            base = lo;
            break;
        }
    }
    fclose(f);
    return base;
}

static void* resolve_remote(pid_t pid, const char* lib, const char* sym) {
    uintptr_t rbase = module_base(pid, lib);
    uintptr_t lbase = module_base(getpid(), lib);
    if (!rbase || !lbase) {
        LOGE("module base missing %s (remote=%" PRIxPTR " local=%" PRIxPTR ")", lib, rbase, lbase);
        return nullptr;
    }
    void* handle = dlopen(lib, RTLD_NOW | RTLD_NOLOAD);
    if (!handle) handle = dlopen(lib, RTLD_NOW);
    if (!handle) {
        LOGE("local dlopen %s failed: %s", lib, dlerror());
        return nullptr;
    }
    void* local = dlsym(handle, sym);
    if (!local) {
        LOGE("dlsym %s failed", sym);
        return nullptr;
    }
  return reinterpret_cast<void*>(rbase + (reinterpret_cast<uintptr_t>(local) - lbase));
}

static bool write_remote(pid_t pid, uintptr_t addr, const void* data, size_t len) {
    const uint8_t* src = static_cast<const uint8_t*>(data);
    size_t off = 0;
    while (off < len) {
        long word = 0;
        size_t chunk = len - off;
        if (chunk > sizeof(word)) chunk = sizeof(word);
        memcpy(&word, src + off, chunk);
        if (ptrace(PTRACE_POKEDATA, pid, reinterpret_cast<void*>(addr + off), word) != 0) {
            LOGE("POKEDATA @%" PRIxPTR ": %s", addr + off, strerror(errno));
            return false;
        }
        off += chunk;
    }
    return true;
}

static bool cont_wait_stop(pid_t pid, int expect_sig) {
    if (ptrace(PTRACE_CONT, pid, nullptr, 0) != 0) {
        LOGE("CONT failed: %s", strerror(errno));
        return false;
    }
    int status = 0;
    if (waitpid(pid, &status, 0) != pid) {
        LOGE("waitpid failed: %s", strerror(errno));
        return false;
    }
    if (!WIFSTOPPED(status)) {
        LOGE("target not stopped status=0x%x", status);
        return false;
    }
  const int sig = WSTOPSIG(status);
    if (sig != expect_sig) {
        LOGE("unexpected stop sig=%d expected=%d", sig, expect_sig);
        return false;
    }
    return true;
}

static bool remote_call(pid_t pid, uintptr_t func, uintptr_t args[8], int nargs, uintptr_t* ret) {
    user_pt_regs saved{};
    if (!get_regs(pid, &saved)) return false;

    user_pt_regs call = saved;
    for (int i = 0; i < nargs && i < 8; ++i) call.regs[i] = args[i];
    call.pc = func;
    call.regs[30] = 0; // return to null → SIGSEGV
    if (!set_regs(pid, &call)) return false;
    if (!cont_wait_stop(pid, SIGSEGV)) {
        set_regs(pid, &saved);
        return false;
    }

    user_pt_regs after{};
    if (!get_regs(pid, &after)) {
        set_regs(pid, &saved);
        return false;
    }
    if (ret) *ret = after.regs[0];
    return set_regs(pid, &saved);
}

static uintptr_t remote_mmap(pid_t pid, size_t size) {
    uintptr_t mmap_fn = reinterpret_cast<uintptr_t>(resolve_remote(pid, "libc.so", "mmap"));
    if (!mmap_fn) return 0;
    uintptr_t args[6] = {
        0,
        size,
        PROT_READ | PROT_WRITE,
        MAP_PRIVATE | MAP_ANONYMOUS,
        static_cast<uintptr_t>(-1),
        0,
    };
    uintptr_t addr = 0;
    if (!remote_call(pid, mmap_fn, args, 6, &addr)) return 0;
    return addr;
}

static uintptr_t remote_dlopen(pid_t pid, uintptr_t path_remote) {
    uintptr_t dlopen_fn = reinterpret_cast<uintptr_t>(resolve_remote(pid, "libdl.so", "dlopen"));
    if (!dlopen_fn) dlopen_fn = reinterpret_cast<uintptr_t>(resolve_remote(pid, "libc.so", "dlopen"));
    if (!dlopen_fn) return 0;
    uintptr_t args[2] = {path_remote, RTLD_NOW};
    uintptr_t handle = 0;
    if (!remote_call(pid, dlopen_fn, args, 2, &handle)) return 0;
    return handle;
}

static uintptr_t remote_dlsym(pid_t pid, uintptr_t handle, const char* sym) {
    uintptr_t dlsym_fn = reinterpret_cast<uintptr_t>(resolve_remote(pid, "libdl.so", "dlsym"));
    if (!dlsym_fn) return 0;
    uintptr_t buf = remote_mmap(pid, 256);
    if (!buf || !write_remote(pid, buf, sym, strlen(sym) + 1)) return 0;
    uintptr_t args[2] = {handle, buf};
    uintptr_t ret = 0;
    if (!remote_call(pid, dlsym_fn, args, 2, &ret)) return 0;
    return ret;
}

static bool maps_contains(pid_t pid, const char* needle) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/maps", pid);
    FILE* f = fopen(path, "r");
    if (!f) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, needle)) {
            found = true;
            break;
        }
    }
    fclose(f);
    return found;
}

static void dirname_of(const char* path, char* out, size_t out_sz) {
    snprintf(out, out_sz, "%s", path);
    char* slash = strrchr(out, '/');
    if (slash) *slash = '\0';
}

static int inject_pid(pid_t pid, const char* lib_path) {
    LOGI("inject pid=%d lib=%s", pid, lib_path);

    if (ptrace(PTRACE_ATTACH, pid, nullptr, nullptr) != 0) {
        LOGE("ATTACH failed: %s", strerror(errno));
        return 1;
    }

    int status = 0;
    if (waitpid(pid, &status, 0) != pid) {
        LOGE("wait after attach failed");
        ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
        return 1;
    }

    char dir[512];
    char shadowhook_path[512];
    dirname_of(lib_path, dir, sizeof(dir));
    snprintf(shadowhook_path, sizeof(shadowhook_path), "%s/libshadowhook.so", dir);

    uintptr_t path_buf = remote_mmap(pid, 4096);
    if (!path_buf) {
        LOGE("remote mmap path failed");
        ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
        return 1;
    }

    int rc = 1;
    uintptr_t sh_path = remote_mmap(pid, 4096);
    if (sh_path && write_remote(pid, sh_path, shadowhook_path, strlen(shadowhook_path) + 1)) {
        uintptr_t sh_handle = remote_dlopen(pid, sh_path);
        LOGI("remote dlopen shadowhook handle=%" PRIxPTR, sh_handle);
    }

    if (!write_remote(pid, path_buf, lib_path, strlen(lib_path) + 1)) {
        LOGE("write lib path failed");
    } else {
        uintptr_t handle = remote_dlopen(pid, path_buf);
        LOGI("remote dlopen agent handle=%" PRIxPTR, handle);
        if (handle != 0 && maps_contains(pid, "libagent.so")) {
            if (injector_install_camera_hooks(pid, handle, remote_dlsym)) {
                LOGI("camera hooks installed via ptrace");
            } else {
                LOGW("camera hook install via ptrace failed (agent may retry in-process)");
            }
            LOGI("inject OK pid=%d", pid);
            rc = 0;
        } else {
            LOGE("inject verify failed handle=%" PRIxPTR, handle);
        }
    }

    ptrace(PTRACE_DETACH, pid, nullptr, nullptr);
    return rc;
}

int main(int argc, char** argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: %s <pid> <libagent.so>\n", argv[0]);
        return 2;
    }
    pid_t pid = static_cast<pid_t>(atoi(argv[1]));
    if (pid <= 0) return 2;
    return inject_pid(pid, argv[2]);
}

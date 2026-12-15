#include "agent_direct_hook.h"
#include "glass_log.h"

#include <cerrno>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>

extern "C" char hook_trampoline_pool[];
extern "C" char hook_orig_bytes[];
extern "C" char hook_trampoline_pool_end[];

namespace {

constexpr size_t kPageSize = 4096;
constexpr size_t kPatchBytes = 16;
constexpr size_t kStubStride = 64;

static size_t g_stub_used = 0;

static bool make_writable(void* addr, size_t len) {
    uintptr_t start = reinterpret_cast<uintptr_t>(addr) & ~(kPageSize - 1);
    uintptr_t end = (reinterpret_cast<uintptr_t>(addr) + len + kPageSize - 1) & ~(kPageSize - 1);
    return mprotect(reinterpret_cast<void*>(start), end - start,
                    PROT_READ | PROT_WRITE | PROT_EXEC) == 0;
}

static void write_abs_jump(void* at, void* dest) {
    uint32_t insn[4] = {
        0x58000051u,
        0xD61F0220u,
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) & 0xFFFFFFFFu),
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) >> 32),
    };
    std::memcpy(at, insn, sizeof(insn));
}

static void* alloc_stub() {
    const size_t cap =
        static_cast<size_t>(hook_trampoline_pool_end - hook_trampoline_pool) / kStubStride;
    if (g_stub_used >= cap) return nullptr;
    void* stub = hook_trampoline_pool + g_stub_used * kStubStride;
    g_stub_used++;
    return stub;
}

} // namespace

void direct_hook_reserve_stubs(size_t used) {
    if (used > g_stub_used) g_stub_used = used;
}

bool direct_hook_arm64(void* target, void* replacement, void** original) {
    if (!target || !replacement || !original) return false;

    void* stub = alloc_stub();
    if (!stub) {
        LOGE("direct_hook: stub pool exhausted");
        return false;
    }

    if (!make_writable(target, kPatchBytes)) {
        LOGE("direct_hook: mprotect target failed: %s", strerror(errno));
        return false;
    }

    uint8_t backup[kPatchBytes];
    std::memcpy(backup, target, kPatchBytes);
    if (reinterpret_cast<uint32_t*>(backup)[0] == 0x58000051u) {
        LOGE("direct_hook: target already patched");
        return false;
    }
    std::memcpy(hook_orig_bytes, backup, kPatchBytes);

    if (!make_writable(stub, kPatchBytes + 16)) {
        LOGE("direct_hook: mprotect stub failed: %s", strerror(errno));
        return false;
    }

    std::memcpy(stub, backup, kPatchBytes);
    write_abs_jump(static_cast<uint8_t*>(stub) + kPatchBytes,
                   static_cast<uint8_t*>(target) + kPatchBytes);

    write_abs_jump(target, replacement);
    __builtin___clear_cache(reinterpret_cast<char*>(target),
                            reinterpret_cast<char*>(target) + kPatchBytes);
    __builtin___clear_cache(reinterpret_cast<char*>(stub),
                            reinterpret_cast<char*>(stub) + kPatchBytes + 16);

    *original = stub;
    return true;
}

#include "agent_art_inline.h"
#include "glass_log.h"

#include <shadowhook.h>
#include <dlfcn.h>
#include <link.h>
#include <atomic>
#include <mutex>
#include <pthread.h>
#include <sys/mman.h>
#include <fcntl.h>
#include <stdio.h>
#include <unistd.h>
#include <vector>
#include <cstring>

namespace agent_art {
namespace {

extern "C" {
extern char agent_art_inline_template[];
extern char agent_art_inline_template_end[];
extern uint64_t agent_art_inline_off_slot[];
extern uint64_t agent_art_inline_off_handler[];
extern uint64_t agent_art_inline_off_orig[];
extern void agent_art_invoke_handler(HookSlot* slot, void* thiz, void* a1, void* a2, void* a3);
}

static size_t g_inline_tpl_size = 0;
static size_t g_inline_off_slot = 0;
static size_t g_inline_off_handler = 0;
static size_t g_inline_off_orig = 0;
static std::mutex g_slots_mu;
static std::vector<HookSlot*> g_slots;
static std::atomic<bool> g_watch_started{false};

static uintptr_t g_libart_lo = 0;
static uintptr_t g_libart_hi = 0;

static bool find_libart_range() {
    if (g_libart_lo) return true;
    struct Ctx {
        uintptr_t lo = 0;
        uintptr_t hi = 0;
    } ctx;
    dl_iterate_phdr(
        [](dl_phdr_info* info, size_t, void* data) -> int {
            const char* name = info->dlpi_name ? info->dlpi_name : "";
            if (!std::strstr(name, "libart.so")) return 0;
            auto* c = static_cast<Ctx*>(data);
            for (int i = 0; i < info->dlpi_phnum; ++i) {
                const ElfW(Phdr)& ph = info->dlpi_phdr[i];
                if (ph.p_type != PT_LOAD) continue;
                uintptr_t seg = info->dlpi_addr + ph.p_vaddr;
                if (c->lo == 0 || seg < c->lo) c->lo = seg;
                uintptr_t end = seg + ph.p_memsz;
                if (end > c->hi) c->hi = end;
            }
            return 1;
        },
        &ctx);
    if (!ctx.lo || ctx.hi <= ctx.lo) return false;
    g_libart_lo = ctx.lo;
    g_libart_hi = ctx.hi;
    return true;
}

static bool in_libart(uintptr_t p) {
    return p >= g_libart_lo && p < g_libart_hi;
}

static uintptr_t read_ptr(const uint8_t* base, size_t off) {
    uintptr_t v = 0;
    std::memcpy(&v, base + off, sizeof(v));
    return v;
}

static void* alloc_exec(size_t size) {
    void* p = mmap(nullptr, size, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return p == MAP_FAILED ? nullptr : p;
}

static void flush_icache(void* start, size_t len) {
    __builtin___clear_cache(static_cast<char*>(start), static_cast<char*>(start) + len);
}

static bool init_inline_template() {
    if (g_inline_tpl_size) return true;
    g_inline_tpl_size = static_cast<size_t>(agent_art_inline_template_end - agent_art_inline_template);
    g_inline_off_slot = static_cast<size_t>(*agent_art_inline_off_slot);
    g_inline_off_handler = static_cast<size_t>(*agent_art_inline_off_handler);
    g_inline_off_orig = static_cast<size_t>(*agent_art_inline_off_orig);
    return g_inline_tpl_size >= 32;
}

static void* make_inline_proxy(HookSlot* slot) {
    size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    size_t map_sz = (g_inline_tpl_size + page - 1) & ~(page - 1);
    void* mem = alloc_exec(map_sz);
    if (!mem) return nullptr;
    std::memcpy(mem, agent_art_inline_template, g_inline_tpl_size);
    auto* base = static_cast<uint8_t*>(mem);
    *reinterpret_cast<HookSlot**>(base + g_inline_off_slot) = slot;
    *reinterpret_cast<void**>(base + g_inline_off_handler) =
        reinterpret_cast<void*>(agent_art_invoke_handler);
    flush_icache(mem, g_inline_tpl_size);
    return mem;
}

static bool install_inline_oat(HookSlot* slot, void* oat_entry) {
    if (!slot || !oat_entry || slot->inline_stub) return false;
    void* proxy = make_inline_proxy(slot);
    if (!proxy) return false;
    void* oat_orig = nullptr;
    void* stub = shadowhook_hook_func_addr(oat_entry, proxy, &oat_orig);
    if (!stub) {
        munmap(proxy, g_inline_tpl_size);
        LOGW("inline hook failed: %s", shadowhook_to_errmsg(shadowhook_get_errno()));
        return false;
    }
    *reinterpret_cast<void**>(static_cast<uint8_t*>(proxy) + g_inline_off_orig) = oat_orig;
    slot->inline_stub = stub;
    slot->inline_proxy = proxy;
    slot->oat_entry = oat_entry;
    LOGI("inline hook installed oat=%p orig=%p", oat_entry, oat_orig);
    return true;
}

static bool is_ignored_quick(HookSlot* slot, uintptr_t quick) {
    if (!quick) return true;
    if (quick == reinterpret_cast<uintptr_t>(slot->trampoline)) return true;
    if (slot->origin_quick && quick == reinterpret_cast<uintptr_t>(slot->origin_quick)) return true;
    if (in_libart(quick)) return true;
    return false;
}

static bool maps_line_for(uintptr_t addr, char* line_out, size_t line_sz) {
    FILE* maps = fopen("/proc/self/maps", "r");
    if (!maps) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), maps)) {
        uintptr_t lo = 0;
        uintptr_t hi = 0;
        if (std::sscanf(line, "%lx-%lx", &lo, &hi) != 2) continue;
        if (addr < lo || addr >= hi) continue;
        std::snprintf(line_out, line_sz, "%s", line);
        found = true;
        break;
    }
    fclose(maps);
    return found;
}

static bool is_oat_code_addr(uintptr_t addr) {
    if (!addr || in_libart(addr)) return false;
    char line[512];
    if (!maps_line_for(addr, line, sizeof(line))) return false;
    if (std::strstr(line, ".oat") == nullptr) return false;
    return std::strstr(line, "r-xp") != nullptr || std::strstr(line, "rwxp") != nullptr;
}

static void* resolve_art_sym_local(const char* name) {
    if (void* sym = dlsym(RTLD_DEFAULT, name)) return sym;
    static const char* kPaths[] = {
        "/apex/com.android.art/lib64/libart.so",
        "libart.so",
        nullptr,
    };
    for (const char* path : kPaths) {
        void* h = dlopen(path, RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen(path, RTLD_NOW);
        if (!h) continue;
        void* sym = dlsym(h, name);
        if (sym) return sym;
    }
    return dlsym(RTLD_DEFAULT, name);
}

static void* query_oat_entry_from_art(uint8_t* art) {
    using Fn = void* (*)(void*);
    static const char* kSyms[] = {
        "_ZNK3art9ArtMethod31GetEntryPointFromQuickCompiledCodeEv",
        "_ZN3art9ArtMethod31GetEntryPointFromQuickCompiledCodeEv",
        nullptr,
    };
    for (const char* sym : kSyms) {
        if (auto fn = reinterpret_cast<Fn>(resolve_art_sym_local(sym))) {
            void* entry = fn(art);
            if (entry && is_oat_code_addr(reinterpret_cast<uintptr_t>(entry))) {
                LOGI("inline art sym %s entry=%p", sym, entry);
                return entry;
            }
        }
    }
    return nullptr;
}

static void try_scan_art_for_oat(HookSlot* slot) {
    if (!slot || !slot->live_art || slot->inline_stub) return;
    if (void* entry = query_oat_entry_from_art(slot->live_art)) {
        install_inline_oat(slot, entry);
        return;
    }
    for (size_t off = 0; off + sizeof(void*) <= 64; off += sizeof(void*)) {
        uintptr_t cand = read_ptr(slot->live_art, off);
        if (is_ignored_quick(slot, cand)) continue;
        if (!is_oat_code_addr(cand)) continue;
        LOGI("inline scan: art=%p off=%zu cand=%p", slot->live_art, off, reinterpret_cast<void*>(cand));
        if (install_inline_oat(slot, reinterpret_cast<void*>(cand))) return;
    }
}

static void poll_once() {
    if (!find_libart_range()) return;
    static int g_poll_n = 0;
    const int n = ++g_poll_n;
    std::lock_guard<std::mutex> lock(g_slots_mu);
    for (HookSlot* slot : g_slots) {
        if (!slot || !slot->live_art || !slot->trampoline || slot->inline_stub) continue;
        uintptr_t quick = read_ptr(slot->live_art, slot->quick_offset);
        if (!is_ignored_quick(slot, quick)) {
            LOGI("inline watch: quick changed art=%p quick=%p", slot->live_art, reinterpret_cast<void*>(quick));
            install_inline_oat(slot, reinterpret_cast<void*>(quick));
            continue;
        }
        if (n % 50 == 0) try_scan_art_for_oat(slot);
    }
}

static void* watch_thread(void*) {
    for (int i = 0; i < 1200; ++i) {
        poll_once();
        usleep(20'000);
    }
    return nullptr;
}

} // namespace

void register_inline_slot(HookSlot* slot) {
    if (!slot) return;
    std::lock_guard<std::mutex> lock(g_slots_mu);
    g_slots.push_back(slot);
}

void start_inline_watch() {
    if (!init_inline_template()) {
        LOGW("inline watch: template init failed");
        return;
    }
    bool expected = false;
    if (!g_watch_started.compare_exchange_strong(expected, true)) return;
    pthread_t t;
    pthread_create(&t, nullptr, watch_thread, nullptr);
    pthread_detach(t);
    LOGI("inline watch started");
}

} // namespace agent_art

#include "agent_art_trampoline.h"
#include "agent_art_hook.h"
#include "agent_jni.h"
#include "glass_log.h"

#include <sys/mman.h>
#include <unistd.h>
#include <atomic>
#include <cstring>

namespace agent_art {
namespace {

extern "C" {
extern char agent_art_trampoline_template[];
extern char agent_art_trampoline_template_end[];
extern uint64_t agent_art_trampoline_off_art[];
extern uint64_t agent_art_trampoline_off_slot[];
extern uint64_t agent_art_trampoline_off_origin[];
extern uint64_t agent_art_trampoline_off_handler[];
}

static size_t g_tpl_size = 0;
static size_t g_off_art = 0;
static size_t g_off_slot = 0;
static size_t g_off_origin = 0;
static size_t g_off_handler = 0;

static void flush_icache(void* start, size_t len) {
    __builtin___clear_cache(static_cast<char*>(start), static_cast<char*>(start) + len);
}

static void* alloc_exec(size_t size) {
    void* p = mmap(nullptr, size, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    return p == MAP_FAILED ? nullptr : p;
}

static bool plausible_jobject(JNIEnv* env, jobject obj) {
    if (!env || !obj) return false;
    uintptr_t p = reinterpret_cast<uintptr_t>(obj);
    if (p < 0x10000) return false;
    jclass c = env->GetObjectClass(obj);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    if (c) env->DeleteLocalRef(c);
    return c != nullptr;
}

} // namespace

extern "C" void agent_art_invoke_handler(HookSlot* slot, void* thiz, void* a1, void* a2, void* a3) {
    static std::atomic<int> g_hits{0};
    int n = g_hits.fetch_add(1);
    if (!slot || !slot->native_hook) return;
    JNIEnv* env = agent_jni_env();
    if (!env) return;
    auto thiz_obj = static_cast<jobject>(thiz);
    if (!plausible_jobject(env, thiz_obj)) {
        if (n < 8) LOGW("hook skip bad thiz=%p", thiz);
        return;
    }
    if (n < 16) LOGI("hook hit #%d thiz=%p a1=%p", n, thiz, a1);
    auto fn = reinterpret_cast<void (*)(JNIEnv*, jobject, jobject, jobject, jobject)>(slot->native_hook);
    fn(env, thiz_obj, static_cast<jobject>(a1), static_cast<jobject>(a2), static_cast<jobject>(a3));
}

bool init_trampoline_runtime() {
    if (g_tpl_size) return true;
    g_tpl_size = static_cast<size_t>(agent_art_trampoline_template_end - agent_art_trampoline_template);
    g_off_art = static_cast<size_t>(*agent_art_trampoline_off_art);
    g_off_slot = static_cast<size_t>(*agent_art_trampoline_off_slot);
    g_off_origin = static_cast<size_t>(*agent_art_trampoline_off_origin);
    g_off_handler = static_cast<size_t>(*agent_art_trampoline_off_handler);
    if (g_tpl_size < 32 || g_off_handler >= g_tpl_size) {
        LOGE("trampoline: bad template size=%zu", g_tpl_size);
        return false;
    }
    LOGI("trampoline: template size=%zu", g_tpl_size);
    return true;
}

void* install_quick_trampoline(HookSlot* slot, uint8_t* target_art, void* origin_quick) {
    if (!slot || !target_art || !origin_quick || !g_tpl_size) return nullptr;
    size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    size_t map_sz = (g_tpl_size + page - 1) & ~(page - 1);
    void* mem = alloc_exec(map_sz);
    if (!mem) return nullptr;
    std::memcpy(mem, agent_art_trampoline_template, g_tpl_size);
    auto* base = static_cast<uint8_t*>(mem);
    *reinterpret_cast<uint8_t**>(base + g_off_art) = target_art;
    *reinterpret_cast<HookSlot**>(base + g_off_slot) = slot;
    *reinterpret_cast<void**>(base + g_off_origin) = origin_quick;
    *reinterpret_cast<void**>(base + g_off_handler) = reinterpret_cast<void*>(agent_art_invoke_handler);
    flush_icache(mem, g_tpl_size);
    slot->origin_quick = origin_quick;
    slot->trampoline = mem;
    return mem;
}

} // namespace agent_art

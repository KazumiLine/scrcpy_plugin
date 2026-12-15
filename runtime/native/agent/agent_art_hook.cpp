#include "agent_art_hook.h"
#include "agent_art_trampoline.h"
#include "agent_art_inline.h"
#include "agent_art_probe.h"
#include "glass_log.h"

#include <cstdarg>
#include <dlfcn.h>
#include <link.h>
#include <pthread.h>
#include <algorithm>
#include <cstring>
#include <mutex>
#include <vector>

namespace agent_art {
namespace {

using ArtMethodPtr = uint8_t*;

static constexpr uint32_t kAccPublic = 0x0001;
static constexpr uint32_t kAccPrivate = 0x0002;
static constexpr uint32_t kAccProtected = 0x0004;
static constexpr uint32_t kAccStatic = 0x0008;
static constexpr uint32_t kAccNative = 0x0100;
static constexpr uint32_t kAccFastNative = 0x00080000;
static constexpr uint32_t kAccCriticalNative = 0x00100000;
static constexpr uint32_t kAccPreCompiled = 0x00200000;
static constexpr uint32_t kAccCompileDontBother = 0x02000000;

static constexpr uint32_t kAccFastInterpreterToInterpreterInvoke = 0x40000000;

struct Layout {
    size_t art_method_size = 0;
    size_t offset_access_flags = 0;
    size_t offset_native_data = 0;
    size_t offset_entry_jni = 0;
    size_t offset_entry_quick = 0;
    void* jni_bridge = nullptr;
    void* interpreter_to_compiled = nullptr;
    bool valid = false;
};

Layout g_layout;
std::mutex g_hook_mu;
jfieldID g_art_method_fid = nullptr;

uintptr_t g_libart_lo = 0;
uintptr_t g_libart_hi = 0;

static uint32_t read_u32(const void* base, size_t off) {
    uint32_t v = 0;
    std::memcpy(&v, static_cast<const uint8_t*>(base) + off, sizeof(v));
    return v;
}

static uintptr_t read_ptr(const void* base, size_t off) {
    uintptr_t v = 0;
    std::memcpy(&v, static_cast<const uint8_t*>(base) + off, sizeof(v));
    return v;
}

static void write_u32(void* base, size_t off, uint32_t v) {
    std::memcpy(static_cast<uint8_t*>(base) + off, &v, sizeof(v));
}

static void write_ptr(void* base, size_t off, uintptr_t v) {
    std::memcpy(static_cast<uint8_t*>(base) + off, &v, sizeof(v));
}

static void prepare_art_method_for_native_hook(ArtMethodPtr art) {
    if (!art || !g_layout.offset_access_flags) return;
    uint32_t af = read_u32(art, g_layout.offset_access_flags);
    af &= ~(kAccPublic | kAccProtected | kAccStatic | kAccFastNative | kAccCriticalNative | kAccPreCompiled);
    af |= kAccPrivate | kAccNative | kAccCompileDontBother;
    write_u32(art, g_layout.offset_access_flags, af);
}

// Legacy native-bridge patch (non-bootclasspath only).
static void patch_art_method_entries(ArtMethodPtr art, void* native_hook, bool rewrite_flags) {
    write_ptr(art, g_layout.offset_entry_jni, reinterpret_cast<uintptr_t>(native_hook));
    write_ptr(art, g_layout.offset_entry_quick, reinterpret_cast<uintptr_t>(g_layout.jni_bridge));
    if (rewrite_flags) prepare_art_method_for_native_hook(art);
}

static void after_hook_prepare(ArtMethodPtr art, bool rewrite_flags) {
    if (!art || !g_layout.offset_access_flags) return;
    uint32_t af = read_u32(art, g_layout.offset_access_flags);
    af &= ~kAccPreCompiled;
    af |= kAccCompileDontBother;
    af &= ~kAccFastInterpreterToInterpreterInvoke;
    if (rewrite_flags) prepare_art_method_for_native_hook(art);
    else write_u32(art, g_layout.offset_access_flags, af);
}

static void patch_quick_entry(ArtMethodPtr art, void* entry) {
    write_ptr(art, g_layout.offset_entry_quick, reinterpret_cast<uintptr_t>(entry));
}

static bool find_libart() {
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

static bool bridge_usable(uintptr_t cand) {
    if (!in_libart(cand)) return false;
    static uintptr_t interp = reinterpret_cast<uintptr_t>(dlsym(RTLD_DEFAULT, "art_quick_to_interpreter_bridge"));
    static uintptr_t resol = reinterpret_cast<uintptr_t>(dlsym(RTLD_DEFAULT, "art_quick_resolution_trampoline"));
    if (interp && cand == interp) return false;
    if (resol && cand == resol) return false;
    return true;
}

static void* resolve_art_sym(const char* name) {
    if (void* sym = dlsym(RTLD_DEFAULT, name)) return sym;
    static const char* kPaths[] = {
        "/apex/com.android.art/lib64/libart.so",
        "/apex/com.android.art/lib/libart.so",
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

static void ensure_art_method_field(JNIEnv* env) {
    if (g_art_method_fid) return;
    jclass exec = env->FindClass("java/lang/reflect/Executable");
    if (!exec || env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    g_art_method_fid = env->GetFieldID(exec, "artMethod", "J");
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(exec);
}

static ArtMethodPtr decode_method(JNIEnv* env, jclass clazz, jmethodID id, bool is_static) {
    if (!id || !clazz) return nullptr;
    jobject reflected = env->ToReflectedMethod(clazz, id, is_static ? JNI_TRUE : JNI_FALSE);
    if (!reflected || env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    ensure_art_method_field(env);
    if (!g_art_method_fid) {
        env->DeleteLocalRef(reflected);
        return nullptr;
    }
    jlong v = env->GetLongField(reflected, g_art_method_fid);
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(reflected);
    return reinterpret_cast<ArtMethodPtr>(static_cast<uintptr_t>(v));
}

static size_t discover_art_method_size(JNIEnv* env, jclass object_class) {
    static const struct {
        const char* name;
        const char* sig;
    } kProbes[] = {
        {"hashCode", "()I"},
        {"equals", "(Ljava/lang/Object;)Z"},
        {"toString", "()Ljava/lang/String;"},
        {"getClass", "()Ljava/lang/Class;"},
        {"notify", "()V"},
    };
    std::vector<uintptr_t> ptrs;
    for (const auto& p : kProbes) {
        jmethodID id = env->GetMethodID(object_class, p.name, p.sig);
        if (env->ExceptionCheck()) env->ExceptionClear();
        ArtMethodPtr art = decode_method(env, object_class, id, false);
        if (art) ptrs.push_back(reinterpret_cast<uintptr_t>(art));
    }
    if (ptrs.size() < 3) return 0;
    std::sort(ptrs.begin(), ptrs.end());
    for (size_t i = 1; i < ptrs.size(); ++i) {
        size_t d = static_cast<size_t>(ptrs[i] - ptrs[i - 1]);
        if (d >= 32 && d <= 512) return d;
    }
    return 0;
}

static size_t discover_access_flags_offset(JNIEnv* env, jclass object_class, size_t am_size) {
    static const struct {
        const char* name;
        const char* sig;
    } kMethods[] = {
        {"getClass", "()Ljava/lang/Class;"},
        {"notify", "()V"},
        {"hashCode", "()I"},
        {"toString", "()Ljava/lang/String;"},
    };
    const void* ams[4] = {};
    for (size_t i = 0; i < 4; ++i) {
        jmethodID id = env->GetMethodID(object_class, kMethods[i].name, kMethods[i].sig);
        if (env->ExceptionCheck()) env->ExceptionClear();
        ArtMethodPtr art = decode_method(env, object_class, id, false);
        if (!art) return static_cast<size_t>(-1);
        ams[i] = art;
    }
    for (size_t off = 0; off + 4 <= am_size; off += 4) {
        bool ok = true;
        for (size_t i = 0; i < 4; ++i) {
            uint32_t low = read_u32(ams[i], off) & 0xffff;
            if ((low & 0x0001) == 0 || (low & ~0x0111u) != 0) {
                ok = false;
                break;
            }
        }
        if (ok) return off;
    }
    return static_cast<size_t>(-1);
}

static void* quick_entry_of(JNIEnv* env, jclass clazz, const char* name, const char* sig, bool is_static,
                            size_t quick_off) {
    jmethodID id = is_static ? env->GetStaticMethodID(clazz, name, sig) : env->GetMethodID(clazz, name, sig);
    if (env->ExceptionCheck()) env->ExceptionClear();
    ArtMethodPtr art = decode_method(env, clazz, id, is_static);
    if (!art) return nullptr;
    uintptr_t q = read_ptr(art, quick_off);
    return q ? reinterpret_cast<void*>(q) : nullptr;
}

static void* discover_jni_bridge(JNIEnv* env, size_t quick_guess, size_t* out_native_data) {
    if (void* sym = resolve_art_sym("art_quick_generic_jni_trampoline")) {
        LOGI("art bridge: generic_jni_trampoline %p", sym);
        return sym;
    }
    ProbeArtLayout probe_layout{};
    if (void* probe = discover_jni_bridge_via_probe(env, &probe_layout)) {
        if (out_native_data && probe_layout.native_data_offset) *out_native_data = probe_layout.native_data_offset;
        return probe;
    }

    static const struct {
        const char* cls;
        const char* name;
        const char* sig;
        bool is_static;
    } kNativeProbes[] = {
        {"android/os/SystemClock", "elapsedRealtimeNanos", "()J", true},
        {"android/os/SystemClock", "uptimeMillis", "()J", true},
        {"java/lang/System", "arraycopy", "(Ljava/lang/Object;ILjava/lang/Object;II)V", true},
        {"java/lang/Object", "internalClone", "(Ljava/lang/Cloneable;)Ljava/lang/Object;", false},
    };
    for (const auto& p : kNativeProbes) {
        jclass c = env->FindClass(p.cls);
        if (!c || env->ExceptionCheck()) {
            env->ExceptionClear();
            continue;
        }
        void* q = quick_entry_of(env, c, p.name, p.sig, p.is_static, quick_guess);
        env->DeleteLocalRef(c);
        if (q && bridge_usable(reinterpret_cast<uintptr_t>(q))) {
            LOGI("art bridge: from %s.%s quick=%p", p.cls, p.name, q);
            return q;
        }
    }

#if defined(__aarch64__)
    void* res_tramp = resolve_art_sym("art_quick_resolution_trampoline");
    if (res_tramp) {
        uintptr_t adj = reinterpret_cast<uintptr_t>(res_tramp) + 0x140;
        if (bridge_usable(adj)) {
            LOGI("art bridge: resolution+0x140 %p", reinterpret_cast<void*>(adj));
            return reinterpret_cast<void*>(adj);
        }
    }
#endif
    return nullptr;
}

} // namespace

bool discover_layout(JNIEnv* env) {
    if (g_layout.valid) return true;
    if (!find_libart()) {
        LOGW("art hook: libart not found");
        return false;
    }
    jclass object_class = env->FindClass("java/lang/Object");
    if (!object_class) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    size_t am_size = discover_art_method_size(env, object_class);
    size_t af_off = discover_access_flags_offset(env, object_class, am_size);
    if (!am_size || af_off == static_cast<size_t>(-1)) {
        env->DeleteLocalRef(object_class);
        LOGW("art hook: layout probe failed size=%zu af=%zu", am_size, af_off);
        return false;
    }
    g_layout.art_method_size = am_size;
    g_layout.offset_access_flags = af_off;
    g_layout.offset_entry_jni = am_size - 2 * sizeof(void*);
    g_layout.offset_entry_quick = am_size - sizeof(void*);
    g_layout.jni_bridge = discover_jni_bridge(env, g_layout.offset_entry_quick, &g_layout.offset_native_data);
    if (!g_layout.offset_native_data) g_layout.offset_native_data = g_layout.offset_entry_jni;
    g_layout.interpreter_to_compiled = resolve_art_sym("artInterpreterToCompiledCodeBridge");
    if (!g_layout.interpreter_to_compiled) {
        g_layout.interpreter_to_compiled = resolve_art_sym("art_interpreter_to_compiled_code_bridge");
    }
    if (!init_trampoline_runtime()) {
        env->DeleteLocalRef(object_class);
        LOGW("art hook: trampoline init failed");
        return false;
    }
    g_layout.valid = g_layout.jni_bridge != nullptr;
    env->DeleteLocalRef(object_class);
    if (!g_layout.valid) {
        LOGW("art hook: JNI bridge not found");
        return false;
    }
    LOGI("art hook layout size=%zu native@%zu jni=%zu quick=%zu bridge=%p",
         g_layout.art_method_size, g_layout.offset_native_data, g_layout.offset_entry_jni,
         g_layout.offset_entry_quick, g_layout.jni_bridge);
    return true;
}

bool hook_java_method(JNIEnv* env, jclass clazz, const char* name, const char* sig, void* native_hook,
                      HookSlot* slot, bool rewrite_flags, bool use_replacement) {
    if (!g_layout.valid || !native_hook || !slot) return false;
    std::lock_guard<std::mutex> lock(g_hook_mu);

    jmethodID target = env->GetMethodID(clazz, name, sig);
    bool is_static = false;
    if (!target || env->ExceptionCheck()) {
        env->ExceptionClear();
        target = nullptr;
    }
    if (!target) {
        target = env->GetStaticMethodID(clazz, name, sig);
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (!target) {
            LOGW("art hook: method not found %s%s", name, sig);
            return false;
        }
        is_static = true;
    }

    ArtMethodPtr art = decode_method(env, clazz, target, is_static);
    if (!art) {
        LOGW("art hook: decode failed for %s", name);
        return false;
    }

    auto* backup = static_cast<ArtMethodPtr>(std::malloc(g_layout.art_method_size));
    if (!backup) return false;
    std::memcpy(backup, art, g_layout.art_method_size);

    void* origin_quick = reinterpret_cast<void*>(read_ptr(art, g_layout.offset_entry_quick));
    if (!origin_quick) {
        std::free(backup);
        LOGW("art hook: no quick entry for %s", name);
        return false;
    }

    slot->original_id = target;
    slot->live_art = art;
    slot->backup_art = backup;
    slot->native_hook = native_hook;
    slot->rewrite_flags = rewrite_flags;
    slot->use_replacement = use_replacement;
    slot->origin_quick = nullptr;
    slot->trampoline = nullptr;
    slot->inline_stub = nullptr;
    slot->inline_proxy = nullptr;
    slot->oat_entry = nullptr;
    slot->quick_offset = g_layout.offset_entry_quick;

    if (use_replacement) {
        void* tramp = install_quick_trampoline(slot, art, origin_quick);
        if (!tramp) {
            std::free(backup);
            slot->live_art = nullptr;
            slot->backup_art = nullptr;
            LOGW("art hook: trampoline failed for %s", name);
            return false;
        }
        after_hook_prepare(art, false);
        patch_quick_entry(art, tramp);
        register_inline_slot(slot);
        start_inline_watch();
        LOGI("art hook installed (replacement) %s%s art=%p quick %p→%p", name, sig, art, origin_quick, tramp);
        return true;
    }

    patch_art_method_entries(art, native_hook, rewrite_flags);
    LOGI("art hook installed (native-bridge) %s%s", name, sig);
    return true;
}

void call_void_instance(JNIEnv* env, const HookSlot& slot, jobject thiz, jobject a1, jobject a2, jobject a3) {
    if (!env || !thiz || !slot.live_art || !slot.backup_art || !slot.original_id) return;
    std::lock_guard<std::mutex> lock(g_hook_mu);
    std::memcpy(slot.live_art, slot.backup_art, g_layout.art_method_size);
    if (slot.use_replacement && slot.origin_quick) {
        patch_quick_entry(slot.live_art, slot.origin_quick);
    }
    if (a3) {
        env->CallVoidMethod(thiz, slot.original_id, a1, a2, a3);
    } else if (a2) {
        env->CallVoidMethod(thiz, slot.original_id, a1, a2);
    } else if (a1) {
        env->CallVoidMethod(thiz, slot.original_id, a1);
    } else {
        env->CallVoidMethod(thiz, slot.original_id);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
    if (slot.use_replacement && slot.trampoline) {
        after_hook_prepare(slot.live_art, false);
        patch_quick_entry(slot.live_art, slot.trampoline);
    } else {
        patch_art_method_entries(slot.live_art, slot.native_hook, slot.rewrite_flags);
    }
}

void prepare_jni_bridge(HookSlot* slot) {
    if (!slot || !slot->live_art || !g_layout.valid) return;
    std::lock_guard<std::mutex> lock(g_hook_mu);
    uint32_t af = read_u32(slot->live_art, g_layout.offset_access_flags);
    af |= kAccNative;
    af &= ~kAccPreCompiled;
    write_u32(slot->live_art, g_layout.offset_access_flags, af);
    write_ptr(slot->live_art, g_layout.offset_entry_jni, reinterpret_cast<uintptr_t>(slot->native_hook));
    write_ptr(slot->live_art, g_layout.offset_entry_quick, reinterpret_cast<uintptr_t>(g_layout.jni_bridge));
}

void* jni_bridge_entry() {
    return g_layout.jni_bridge;
}

} // namespace agent_art

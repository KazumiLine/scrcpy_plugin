#include "agent_camera.h"
#include "agent_camera_parcel.h"
#include "agent_direct_hook.h"
#include "agent_surface_native.h"
#include "agent_targets.h"
#include "agent_video.h"
#include "glass_log.h"

#include <android/native_window.h>
#include <shadowhook.h>

#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <string>
#include <unistd.h>
#include <vector>

extern "C" char hook_trampoline_pool[];
extern "C" char hook_orig_bytes[];

void emit_camera_open_once();

namespace camera_hook {

constexpr size_t kPatchBytes = 16;
constexpr uint32_t kAbsJumpInsn0 = 0x58000051u;

static void write_abs_jump(void* at, void* dest) {
    uint32_t insn[4] = {
        kAbsJumpInsn0,
        0xD61F0220u,
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) & 0xFFFFFFFFu),
        static_cast<uint32_t>(reinterpret_cast<uintptr_t>(dest) >> 32),
    };
    std::memcpy(at, insn, sizeof(insn));
}

/** Recover stub when a re-inject stored jump-insns instead of the real prologue. */
static void repair_trampoline(void* on_transact_sym) {
    if (!on_transact_sym) return;

    uint32_t stub_head = 0;
    std::memcpy(&stub_head, hook_trampoline_pool, sizeof(stub_head));
    if (stub_head != kAbsJumpInsn0) return;

    uint32_t orig_head = 0;
    std::memcpy(&orig_head, hook_orig_bytes, sizeof(orig_head));
    if (orig_head == kAbsJumpInsn0 || orig_head == 0x1f1f1f1fu) {
        LOGE("camera trampoline corrupt; restart cameraserver and re-inject");
        return;
    }

    uint8_t tramp[kPatchBytes + 16];
    std::memcpy(tramp, hook_orig_bytes, kPatchBytes);
    write_abs_jump(tramp + kPatchBytes, static_cast<uint8_t*>(on_transact_sym) + kPatchBytes);
    std::memcpy(hook_trampoline_pool, tramp, sizeof(tramp));
    __builtin___clear_cache(hook_trampoline_pool, hook_trampoline_pool + sizeof(tramp));
    LOGI("camera trampoline repaired orig=%p", reinterpret_cast<void*>(hook_trampoline_pool));
}

constexpr size_t kScasiSessionConfigOffset = 40;

struct ViewSurface {
    uint8_t bytes[16];
};

struct BinderStatus {
    int32_t exception_code = 0;
    int32_t error_code = 0;
};

struct OutputConfigVec {
    void* begin;
    void* end;
    void* cap;
};

using CreateStreamFn = BinderStatus (*)(void*, const void*, int*);
using ConfigureStreamsFn = BinderStatus (*)(void*, const void*, void*);
using OnTransactFn = int32_t (*)(void*, uint32_t, const void*, void*, uint32_t);

using GetSurfacesFn = const std::vector<ViewSurface>* (*)(const void*);
using GetPhysicalCameraIdFn = const std::string* (*)(const void*);
using OcCtorFn = void (*)(void*, void*, int, const std::string&, int, bool);
using OcDtorFn = void (*)(void*);

static CreateStreamFn g_orig_create_stream = nullptr;
static ConfigureStreamsFn g_orig_configure_streams = nullptr;
static OnTransactFn g_orig_on_transact = nullptr;
static void* g_create_stream_stub = nullptr;
static void* g_configure_streams_stub = nullptr;
static void* g_on_transact_stub = nullptr;
static std::atomic<bool> g_installed{false};
static std::atomic<bool> g_redirected{false};

static GetSurfacesFn resolve_get_surfaces() {
    return reinterpret_cast<GetSurfacesFn>(dlsym(
        RTLD_DEFAULT, "_ZNK7android8hardware7camera26params19OutputConfiguration11getSurfacesEv"));
}

static OcCtorFn resolve_oc_ctor() {
    return reinterpret_cast<OcCtorFn>(dlsym(
        RTLD_DEFAULT,
        "_ZN7android8hardware7camera26params19OutputConfigurationC1ERNS_4view7SurfaceEiRKNSt3__112basic_stringIcNS7_11char_traitsIcEENS7_9allocatorIcEEEEib"));
}

static OcDtorFn resolve_oc_dtor() {
    return reinterpret_cast<OcDtorFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android8hardware7camera26params19OutputConfigurationD1Ev"));
}

static GetPhysicalCameraIdFn resolve_get_physical_camera_id() {
    return reinterpret_cast<GetPhysicalCameraIdFn>(dlsym(
        RTLD_DEFAULT,
        "_ZNK7android8hardware7camera26params19OutputConfiguration19getPhysicalCameraIdEv"));
}

static bool redirect_output_configuration(void* output_config) {
    static GetSurfacesFn get_surfaces = resolve_get_surfaces();
    static OcCtorFn oc_ctor = resolve_oc_ctor();
    static OcDtorFn oc_dtor = resolve_oc_dtor();
    static GetPhysicalCameraIdFn get_phys_id = resolve_get_physical_camera_id();

    if (!get_surfaces || !oc_ctor || !oc_dtor) {
        LOGW("camera redirect: OutputConfiguration helpers missing");
        return false;
    }

    const auto* surfaces = get_surfaces(output_config);
    if (!surfaces || surfaces->empty()) {
        LOGW("camera redirect: no surfaces in OutputConfiguration");
        return false;
    }

    ViewSurface preview = (*surfaces)[0];
    ANativeWindow* window = agent_native_window_from_view(preview.bytes);
    if (!window) {
        LOGW("camera redirect: native ANativeWindow from preview failed");
        return false;
    }

    ViewSurface dummy{};
    if (!agent_native_dummy_view_surface(dummy.bytes)) {
        LOGW("camera redirect: native dummy Surface failed");
        return false;
    }

    std::string phys_id;
    if (get_phys_id) {
        const std::string* id = get_phys_id(output_config);
        if (id) phys_id = *id;
    }

    oc_dtor(output_config);
    oc_ctor(output_config, dummy.bytes, 0, phys_id, 0, false);

    if (!g_redirected.exchange(true)) {
        LOGI("camera redirect preview→dummy (cameraserver, uid=%d)", getuid());
        emit_camera_open_once();
        agent_video_start(window);
    } else {
        ANativeWindow_release(window);
    }
    return true;
}

static bool redirect_scasi_outputs(void* session_config_and_stream_ids) {
    if (!session_config_and_stream_ids) return false;
    auto* base = reinterpret_cast<uint8_t*>(session_config_and_stream_ids);
    void* session_cfg = base + kScasiSessionConfigOffset;
    auto* outputs = reinterpret_cast<OutputConfigVec*>(session_cfg);
    if (!outputs->begin || outputs->begin == outputs->end) return false;
    return redirect_output_configuration(outputs->begin);
}

static BinderStatus hook_configure_streams(void* thiz, const void* config, void* out_ids) {
    LOGI("configureStreams hook hit redirected=%d", g_redirected.load() ? 1 : 0);
    if (!g_orig_configure_streams) {
        BinderStatus bad;
        bad.exception_code = -1;
        return bad;
    }
    void* mutable_config = const_cast<void*>(config);
    if (!g_redirected.load() && mutable_config) {
        if (!redirect_scasi_outputs(mutable_config)) {
            LOGW("configureStreams: redirect failed");
        }
    }
    return g_orig_configure_streams(thiz, config, out_ids);
}

static BinderStatus hook_create_stream(void* thiz, const void* config, int* stream_id) {
    if (!g_orig_create_stream) {
        BinderStatus bad;
        bad.exception_code = -1;
        return bad;
    }
    LOGI("createStream hook hit redirected=%d", g_redirected.load() ? 1 : 0);
    void* mutable_config = const_cast<void*>(config);
    if (!g_redirected.load() && mutable_config && stream_id) {
        if (!redirect_output_configuration(mutable_config)) {
            LOGW("createStream: redirect failed");
        }
    }
    return g_orig_create_stream(thiz, config, stream_id);
}

static int32_t hook_on_transact(void* thiz, uint32_t code, const void* data, void* reply, uint32_t flags) {
    // Parcel redirect disabled until configureStreams (batch API) is handled safely.
    (void)data;
    (void)code;
    if (!g_orig_on_transact) {
        LOGE("onTransact orig missing code=%u", code);
        return -1;
    }
    return g_orig_on_transact(thiz, code, data, reply, flags);
}

static void* hook_sym(void* sym, void* hook, void** orig) {
    if (!sym) return nullptr;
    if (agent_in_cameraserver()) {
        return direct_hook_arm64(sym, hook, orig) ? sym : nullptr;
    }
    return shadowhook_hook_func_addr(sym, hook, orig);
}

static void* hook_sym_name(const char* lib, const char* sym, void* hook, void** orig) {
    if (agent_in_cameraserver()) {
        void* handle = dlopen(lib, RTLD_NOW | RTLD_NOLOAD);
        if (!handle) handle = dlopen(lib, RTLD_NOW);
        void* addr = handle ? dlsym(handle, sym) : nullptr;
        if (!addr) addr = dlsym(RTLD_DEFAULT, sym);
        return addr && direct_hook_arm64(addr, hook, orig) ? addr : nullptr;
    }
    return shadowhook_hook_sym_name(lib, sym, hook, orig);
}

bool install_hooks() {
    if (g_installed.exchange(true)) return true;

    dlopen("libcamera_client.so", RTLD_NOW);
    dlopen("libgui.so", RTLD_NOW);
    dlopen("libbinder.so", RTLD_NOW);

    if (agent_in_cameraserver()) {
        static const char* kOnTransact =
            "_ZN7android8hardware7camera218BnCameraDeviceUser10onTransactEjRKNS_6ParcelEPS3_j";
        void* on_transact_sym = dlsym(RTLD_DEFAULT, kOnTransact);

        for (int i = 0; i < 100; ++i) {
            uint32_t head = 0;
            std::memcpy(&head, on_transact_sym, sizeof(head));
            if (head == 0x58000051u) {
                repair_trampoline(on_transact_sym);
                g_orig_on_transact = reinterpret_cast<OnTransactFn>(hook_trampoline_pool);
                g_on_transact_stub = on_transact_sym;
                LOGI("camera onTransact hook preinstalled by injector orig=%p",
                     reinterpret_cast<void*>(g_orig_on_transact));
                direct_hook_reserve_stubs(1);
                break;
            }
            usleep(5000);
        }

        if (!g_on_transact_stub) {
            g_on_transact_stub = hook_sym(on_transact_sym, reinterpret_cast<void*>(hook_on_transact),
                                          reinterpret_cast<void**>(&g_orig_on_transact));
            if (!g_on_transact_stub) {
                g_on_transact_stub = hook_sym_name("libcamera_client.so", kOnTransact,
                                                   reinterpret_cast<void*>(hook_on_transact),
                                                   reinterpret_cast<void**>(&g_orig_on_transact));
            }
        }
        if (g_on_transact_stub) {
            LOGI("camera BnCameraDeviceUser.onTransact hook installed orig=%p",
                 reinterpret_cast<void*>(g_orig_on_transact));
        } else {
            LOGW("onTransact hook failed: direct hook");
        }
    }

    static const char* kServerConfigureStreams[] = {
        "_ZN7android18CameraDeviceClient16configureStreamsERKN7android8hardware7camera25utils32"
        "SessionConfigurationAndStreamIdsEPNS3_23OutputAndInputStreamIdsE",
        "_ZN7android18CameraDeviceClient16configureStreamsERKNS_8hardware6camera25utils32"
        "SessionConfigurationAndStreamIdsEPNS4_23OutputAndInputStreamIdsE",
        nullptr,
    };
    static const char* kServerCreateStream[] = {
        "_ZN7android18CameraDeviceClient12createStreamERKN7android8hardware7camera26params19"
        "OutputConfigurationEPi",
        "_ZN7android18CameraDeviceClient12createStreamERKNS_8hardware6camera26params19"
        "OutputConfigurationEPi",
        nullptr,
    };

    if (agent_in_cameraserver()) {
        for (const char** sym = kServerConfigureStreams; *sym && !g_configure_streams_stub; ++sym) {
            void* configure_sym = dlsym(RTLD_DEFAULT, *sym);
            if (!configure_sym) continue;
            g_configure_streams_stub =
                hook_sym(configure_sym, reinterpret_cast<void*>(hook_configure_streams),
                         reinterpret_cast<void**>(&g_orig_configure_streams));
            if (g_configure_streams_stub) {
                LOGI("camera CameraDeviceClient.configureStreams hook installed (%s)", *sym);
            }
        }
        for (const char** sym = kServerCreateStream; *sym && !g_create_stream_stub; ++sym) {
            void* create_sym = dlsym(RTLD_DEFAULT, *sym);
            if (!create_sym) continue;
            g_create_stream_stub =
                hook_sym(create_sym, reinterpret_cast<void*>(hook_create_stream),
                         reinterpret_cast<void**>(&g_orig_create_stream));
            if (g_create_stream_stub) {
                LOGI("camera CameraDeviceClient.createStream hook installed (%s)", *sym);
            }
        }
    }

    // Client-side Bp hooks (non-cameraserver).
    if (!agent_in_cameraserver()) {
    static const char* kCreateStream =
        "_ZN7android8hardware7camera218BpCameraDeviceUser12createStreamERKNS1_6params19OutputConfigurationEPi";
    void* create_sym = dlsym(RTLD_DEFAULT, kCreateStream);
    g_create_stream_stub =
        hook_sym(create_sym, reinterpret_cast<void*>(hook_create_stream),
                 reinterpret_cast<void**>(&g_orig_create_stream));
    if (!g_create_stream_stub) {
        g_create_stream_stub = hook_sym_name("libcamera_client.so", kCreateStream,
                                             reinterpret_cast<void*>(hook_create_stream),
                                             reinterpret_cast<void**>(&g_orig_create_stream));
    }
    if (g_create_stream_stub) {
        LOGI("camera BpCameraDeviceUser.createStream hook installed (NDK path)");
    }

    static const char* kConfigureStreams =
        "_ZN7android8hardware7camera218BpCameraDeviceUser16configureStreamsERKNS1_5utils32SessionConfigurationAndStreamIdsEPNS3_23OutputAndInputStreamIdsE";
    void* configure_sym = dlsym(RTLD_DEFAULT, kConfigureStreams);
    g_configure_streams_stub =
        hook_sym(configure_sym, reinterpret_cast<void*>(hook_configure_streams),
                 reinterpret_cast<void**>(&g_orig_configure_streams));
    if (!g_configure_streams_stub) {
        g_configure_streams_stub = hook_sym_name("libcamera_client.so", kConfigureStreams,
                                                 reinterpret_cast<void*>(hook_configure_streams),
                                                 reinterpret_cast<void**>(&g_orig_configure_streams));
    }
    if (g_configure_streams_stub) {
        LOGI("camera BpCameraDeviceUser.configureStreams hook installed (NDK path)");
    }
    }

    if (!g_on_transact_stub && !g_create_stream_stub && !g_configure_streams_stub) {
        g_installed.store(false);
        return false;
    }
    return true;
}

extern "C" __attribute__((visibility("default"))) int32_t agent_export_on_transact(
    void* thiz, uint32_t code, const void* data, void* reply, uint32_t flags) {
    return hook_on_transact(thiz, code, data, reply, flags);
}

} // namespace camera_hook

bool install_camera_hook() {
    return camera_hook::install_hooks();
}

#include "agent_camera_parcel.h"
#include "agent_surface_native.h"
#include "agent_video.h"
#include "glass_log.h"

#include <android/native_window.h>
#include <dlfcn.h>
#include <atomic>
#include <cstring>
#include <string>
#include <unistd.h>
#include <vector>

void emit_camera_open_once();

namespace {

constexpr size_t kOcStorageBytes = 4096;
constexpr size_t kParcelBackupMax = 4096;
static const char kCameraDeviceUser[] = "android.hardware.camera2.ICameraDeviceUser";

struct ViewSurface {
    uint8_t bytes[16];
};

using ParcelDataFn = const uint8_t* (*)(const void* parcel);
using ParcelDataSizeFn = size_t (*)(const void* parcel);
using ParcelSetDataFn = void (*)(void* parcel, const uint8_t* data, size_t len);
using ParcelDataPosFn = size_t (*)(const void* parcel);
using ParcelSetDataPosFn = void (*)(const void* parcel, size_t pos);
using ParcelSetDataSizeFn = void (*)(void* parcel, size_t size);
using ParcelEnforceFn = void (*)(const void* parcel, const char* desc, size_t len, void* ipc);
using ParcelWriteTokenFn = void (*)(void* parcel, const char* desc, size_t len);
using ParcelWriteInt32Fn = void (*)(void* parcel, int32_t val);
using ParcelReadInt32Fn = int32_t (*)(const void* parcel);

using OcDefaultCtorFn = void (*)(void* oc);
using OcDtorFn = void (*)(void* oc);
using OcReadParcelFn = int32_t (*)(void* oc, const void* parcel);
using OcWriteParcelFn = void (*)(const void* oc, void* parcel);

using GetSurfacesFn = const std::vector<ViewSurface>* (*)(const void*);
using GetPhysicalCameraIdFn = const std::string* (*)(const void*);
using OcCtorSurfaceFn = void (*)(void*, void*, int, const std::string&, int, bool);

static std::atomic<bool> g_redirected{false};

struct ParcelApi {
    ParcelDataFn data = nullptr;
    ParcelDataSizeFn data_size = nullptr;
    ParcelSetDataFn set_data = nullptr;
    ParcelDataPosFn data_pos = nullptr;
    ParcelSetDataPosFn set_pos = nullptr;
    ParcelSetDataSizeFn set_size = nullptr;
    ParcelEnforceFn enforce = nullptr;
    ParcelWriteTokenFn write_token = nullptr;
    ParcelWriteInt32Fn write_int32 = nullptr;
    ParcelReadInt32Fn read_int32 = nullptr;
};

struct OcApi {
    OcDefaultCtorFn default_ctor = nullptr;
    OcDtorFn dtor = nullptr;
    OcReadParcelFn read_parcel = nullptr;
    OcWriteParcelFn write_parcel = nullptr;
    GetSurfacesFn get_surfaces = nullptr;
    GetPhysicalCameraIdFn get_phys_id = nullptr;
    OcCtorSurfaceFn ctor_surface = nullptr;
};

/** Legacy HIDL marker + OutputConfiguration; AIDL writes OC directly. */
static bool try_read_output_configuration(const void* parcel, void* oc, const ParcelApi& p,
                                          const OcApi& o, bool legacy_marker) {
    if (legacy_marker) {
        const int32_t marker = p.read_int32 ? p.read_int32(parcel) : 0;
        if (marker == 0) return false;
    }
    return o.read_parcel && o.read_parcel(oc, parcel) == 0;
}

static bool resolve_apis(ParcelApi& p, OcApi& o) {
    static ParcelApi parcel_api{};
    static OcApi oc_api{};
    static bool once = false;
    if (once) {
        p = parcel_api;
        o = oc_api;
        return p.data && p.set_data && o.read_parcel && o.write_parcel;
    }
    once = true;
    parcel_api.data = reinterpret_cast<ParcelDataFn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel4dataEv"));
    parcel_api.data_size = reinterpret_cast<ParcelDataSizeFn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel8dataSizeEv"));
    parcel_api.set_data = reinterpret_cast<ParcelSetDataFn>(
        dlsym(RTLD_DEFAULT, "_ZN7android6Parcel7setDataEPKhm"));
    parcel_api.data_pos = reinterpret_cast<ParcelDataPosFn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel12dataPositionEv"));
    parcel_api.set_pos = reinterpret_cast<ParcelSetDataPosFn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel15setDataPositionEm"));
    parcel_api.set_size = reinterpret_cast<ParcelSetDataSizeFn>(
        dlsym(RTLD_DEFAULT, "_ZN7android6Parcel11setDataSizeEm"));
    parcel_api.enforce = reinterpret_cast<ParcelEnforceFn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel16enforceInterfaceEPKDsmPNS_14IPCThreadStateE"));
    parcel_api.write_token = reinterpret_cast<ParcelWriteTokenFn>(
        dlsym(RTLD_DEFAULT, "_ZN7android6Parcel19writeInterfaceTokenEPKDsm"));
    parcel_api.write_int32 = reinterpret_cast<ParcelWriteInt32Fn>(
        dlsym(RTLD_DEFAULT, "_ZN7android6Parcel10writeInt32Ei"));
    parcel_api.read_int32 = reinterpret_cast<ParcelReadInt32Fn>(
        dlsym(RTLD_DEFAULT, "_ZNK7android6Parcel9readInt32Ev"));

    oc_api.default_ctor = reinterpret_cast<OcDefaultCtorFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android8hardware7camera26params19OutputConfigurationC1Ev"));
    oc_api.dtor = reinterpret_cast<OcDtorFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android8hardware7camera26params19OutputConfigurationD1Ev"));
    oc_api.read_parcel = reinterpret_cast<OcReadParcelFn>(dlsym(
        RTLD_DEFAULT,
        "_ZN7android8hardware7camera26params19OutputConfiguration14readFromParcelEPKNS_6ParcelE"));
    oc_api.write_parcel = reinterpret_cast<OcWriteParcelFn>(dlsym(
        RTLD_DEFAULT,
        "_ZNK7android8hardware7camera26params19OutputConfiguration13writeToParcelEPNS_6ParcelE"));
    oc_api.get_surfaces = reinterpret_cast<GetSurfacesFn>(dlsym(
        RTLD_DEFAULT, "_ZNK7android8hardware7camera26params19OutputConfiguration11getSurfacesEv"));
    oc_api.get_phys_id = reinterpret_cast<GetPhysicalCameraIdFn>(dlsym(
        RTLD_DEFAULT,
        "_ZNK7android8hardware7camera26params19OutputConfiguration19getPhysicalCameraIdEv"));
    oc_api.ctor_surface = reinterpret_cast<OcCtorSurfaceFn>(dlsym(
        RTLD_DEFAULT,
        "_ZN7android8hardware7camera26params19OutputConfigurationC1ERNS_4view7SurfaceEiRKNSt3__112basic_stringIcNS7_11char_traitsIcEENS7_9allocatorIcEEEEib"));

    p = parcel_api;
    o = oc_api;
    return p.data && p.set_data && o.read_parcel && o.write_parcel && o.dtor;
}

static void restore_parcel(void* parcel, const ParcelApi& p, const std::vector<uint8_t>& backup) {
    if (!backup.empty() && p.set_data) {
        p.set_data(parcel, backup.data(), backup.size());
    }
    if (p.set_pos) p.set_pos(parcel, 0);
}

static bool redirect_output_configuration(void* output_config, const OcApi& api) {
    if (!api.get_surfaces || !api.ctor_surface || !api.dtor) {
        LOGW("parcel redirect: OutputConfiguration helpers missing");
        return false;
    }
    const auto* surfaces = api.get_surfaces(output_config);
    if (!surfaces || surfaces->empty()) {
        return false;
    }

    ViewSurface preview = (*surfaces)[0];
    ANativeWindow* window = agent_native_window_from_view(preview.bytes);
    if (!window) {
        LOGW("parcel redirect: ANativeWindow from preview failed");
        return false;
    }

    ViewSurface dummy{};
    if (!agent_native_dummy_view_surface(dummy.bytes)) {
        LOGW("parcel redirect: dummy Surface failed");
        ANativeWindow_release(window);
        return false;
    }

    std::string phys_id;
    if (api.get_phys_id) {
        const std::string* id = api.get_phys_id(output_config);
        if (id) phys_id = *id;
    }

    api.dtor(output_config);
    api.ctor_surface(output_config, dummy.bytes, 0, phys_id, 0, false);

    if (!g_redirected.exchange(true)) {
        LOGI("camera redirect preview→dummy (CREATE_STREAM parcel, uid=%d)", getuid());
        emit_camera_open_once();
        agent_video_start(window);
    } else {
        ANativeWindow_release(window);
    }
    return true;
}

static void rebuild_create_stream_parcel(void* parcel, const void* oc, const ParcelApi& p, const OcApi& o) {
    p.set_size(parcel, 0);
    p.set_pos(parcel, 0);
    p.write_token(parcel, kCameraDeviceUser, sizeof(kCameraDeviceUser) - 1);
    p.write_int32(parcel, 1);
    o.write_parcel(oc, parcel);
    p.set_pos(parcel, 0);
}

} // namespace

bool agent_redirect_create_stream_parcel(void* parcel) {
    return agent_try_redirect_create_stream_parcel(parcel, 0);
}

bool agent_try_redirect_create_stream_parcel(void* parcel, uint32_t transaction_code) {
    if (!parcel || g_redirected.load()) return false;

    ParcelApi p{};
    OcApi o{};
    if (!resolve_apis(p, o)) {
        LOGW("parcel redirect: binder/camera API resolve failed");
        return false;
    }

    const size_t parcel_len = p.data_size(parcel);
    if (parcel_len == 0 || parcel_len > kParcelBackupMax) return false;

    const uint8_t* raw = p.data(parcel);
    if (!raw) return false;
    const std::vector<uint8_t> backup(raw, raw + parcel_len);

    alignas(16) uint8_t oc[kOcStorageBytes];
    std::memset(oc, 0, sizeof(oc));
    if (o.default_ctor) o.default_ctor(oc);

    if (p.enforce) {
        p.enforce(parcel, kCameraDeviceUser, sizeof(kCameraDeviceUser) - 1, nullptr);
    }

    bool parsed = try_read_output_configuration(parcel, oc, p, o, true);
    if (!parsed) {
        restore_parcel(parcel, p, backup);
        if (p.enforce) {
            p.enforce(parcel, kCameraDeviceUser, sizeof(kCameraDeviceUser) - 1, nullptr);
        }
        parsed = try_read_output_configuration(parcel, oc, p, o, false);
    }

    if (!parsed) {
        restore_parcel(parcel, p, backup);
        o.dtor(oc);
        return false;
    }

    const bool ok = redirect_output_configuration(oc, o);
    if (ok) {
        rebuild_create_stream_parcel(parcel, oc, p, o);
        LOGI("CREATE_STREAM parcel rewritten (code=%u)", transaction_code);
    } else {
        restore_parcel(parcel, p, backup);
    }

    o.dtor(oc);
    return ok;
}

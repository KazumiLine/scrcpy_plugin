#include "agent_surface_native.h"
#include "glass_log.h"

#include <dlfcn.h>
#include <cstring>

namespace {

using ToSurfaceFn = void (*)(const void* view_surface, void* out_sp_surface, bool release);
using FromSurfaceFn = void (*)(void* out_view_surface, const void* sp_surface);
using CreateBqFn = void (*)(void* out_producer_sp, void* out_consumer_sp, bool consumerIsSurfaceFlinger);

// android::Surface::Surface(sp<IGraphicBufferProducer> const&, bool, sp<IBinder> const&)
using SurfaceCtorFn = void (*)(void* out_sp_surface, const void* producer_sp, bool, const void* parent_binder_sp);

static void clear_sp(void* sp16) {
    std::memset(sp16, 0, 16);
}

static void* sp_get(const void* sp16) {
    void* p = nullptr;
    std::memcpy(&p, sp16, sizeof(p));
    return p;
}

} // namespace

ANativeWindow* agent_native_window_from_view(const void* view_surface_16) {
    if (!view_surface_16) return nullptr;
    static ToSurfaceFn to_surface = reinterpret_cast<ToSurfaceFn>(dlsym(
        RTLD_DEFAULT, "_ZNK7android4view7Surface9toSurfaceEb"));
    if (!to_surface) {
        LOGW("native surface: toSurface missing");
        return nullptr;
    }
    alignas(16) uint8_t sp_surface[16];
    clear_sp(sp_surface);
    to_surface(view_surface_16, sp_surface, false);
    void* raw = sp_get(sp_surface);
    if (!raw) return nullptr;
    // android::Surface inherits ANativeWindow.
    return reinterpret_cast<ANativeWindow*>(raw);
}

bool agent_native_dummy_view_surface(void* out_view_surface_16) {
    if (!out_view_surface_16) return false;
    static CreateBqFn create_bq = reinterpret_cast<CreateBqFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android11BufferQueue17createBufferQueueEPNS_2spINS_22IGraphicBufferProducerEEEPNS1_INS_22IGraphicBufferConsumerEEEb"));
    static SurfaceCtorFn surface_ctor = reinterpret_cast<SurfaceCtorFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android7SurfaceC1ERKNS_2spINS_22IGraphicBufferProducerEEEbRKNS1_INS_7IBinderEEE"));
    static FromSurfaceFn from_surface = reinterpret_cast<FromSurfaceFn>(dlsym(
        RTLD_DEFAULT, "_ZN7android4view7Surface11fromSurfaceERKNS_2spINS_7SurfaceEEE"));
    if (!create_bq || !surface_ctor || !from_surface) {
        LOGW("native dummy: bq=%p ctor=%p from=%p", reinterpret_cast<void*>(create_bq),
             reinterpret_cast<void*>(surface_ctor), reinterpret_cast<void*>(from_surface));
        return false;
    }
    alignas(16) uint8_t producer_sp[16];
    alignas(16) uint8_t consumer_sp[16];
    alignas(16) uint8_t android_surface_sp[16];
    alignas(16) uint8_t parent_binder_sp[16];
    clear_sp(producer_sp);
    clear_sp(consumer_sp);
    clear_sp(android_surface_sp);
    clear_sp(parent_binder_sp);
    create_bq(producer_sp, consumer_sp, false);
    if (!sp_get(producer_sp)) return false;
    surface_ctor(android_surface_sp, producer_sp, true, parent_binder_sp);
    if (!sp_get(android_surface_sp)) return false;
    from_surface(out_view_surface_16, android_surface_sp);
    return true;
}

// Example embedded mod for SurfLoader.
//
// It shows the whole mod lifecycle:
//   1. Export sl_mod_entry() returning a static descriptor.
//   2. Log loader/module information through the host API.
//   3. Optionally install an inline hook on eglSwapBuffers() and count frames
//      (only when built with -DSL_DEMO_HOOK_EGL=1 / SURFLOADER_DEMO_HOOK_EGL=ON).
//
// Build output: dist/arm64-v8a/libslmod_demo.so. It is an explicit example
// artifact (import-only) and is not bundled into patched APKs by default.

#include <surfloader/abi.h>

#include <atomic>
#include <cstdint>

#ifdef SL_DEMO_HOOK_EGL
#include <EGL/egl.h>
#include <dlfcn.h>
#endif

namespace {

const sl_api* g_api = nullptr;
#ifdef SL_DEMO_HOOK_EGL
std::atomic<uint64_t> g_frames{0};
EGLBoolean (*g_original_swap_buffers)(EGLDisplay, EGLSurface) = nullptr;

EGLBoolean hook_swap_buffers(EGLDisplay display, EGLSurface surface) {
    const uint64_t frame = g_frames.fetch_add(1, std::memory_order_relaxed) + 1;
    if (frame == 1 || frame % 600 == 0) {
        if (g_api != nullptr && g_api->log != nullptr) {
            g_api->log(SL_LOG_INFO, "demo", "eglSwapBuffers hook: frame %llu",
                       static_cast<unsigned long long>(frame));
        }
    }
    return g_original_swap_buffers(display, surface);
}
#endif

void log_module(const sl_api* api, const char* name) {
    sl_module_info info{};
    if (api->module_find(name, &info) == 0) {
        api->log(SL_LOG_INFO, "demo", "%s base=0x%llx size=0x%zx path=%s", name,
                 static_cast<unsigned long long>(info.base), info.size, info.path);
    } else {
        api->log(SL_LOG_INFO, "demo", "%s is not loaded", name);
    }
}

#ifdef SL_DEMO_HOOK_EGL
bool install_frame_hook(const sl_api* api) {
    // libEGL is normally mapped by the time Unity's rendering thread starts.
    // Loading it here (or finding the already loaded copy) keeps the demo
    // independent of the exact load order.
    void* egl = dlopen("libEGL.so", RTLD_NOW | RTLD_NOLOAD);
    if (egl == nullptr) egl = dlopen("libEGL.so", RTLD_NOW);
    if (egl == nullptr) {
        api->log(SL_LOG_WARN, "demo", "could not open libEGL.so: %s", dlerror());
        return false;
    }
    void* target = dlsym(egl, "eglSwapBuffers");
    if (target == nullptr) {
        api->log(SL_LOG_WARN, "demo", "eglSwapBuffers not found in libEGL.so");
        dlclose(egl);
        return false;
    }

    // Store the trampoline directly into the global used by the hook: once
    // DobbyHook patches the target, another thread may call it immediately.
    void* original = nullptr;
    const int rc = api->hook_attach(
        target,
        reinterpret_cast<void*>(&hook_swap_buffers),
        reinterpret_cast<void**>(&g_original_swap_buffers));
    original = reinterpret_cast<void*>(g_original_swap_buffers);
    if (rc != 0 || original == nullptr) {
        api->log(SL_LOG_WARN, "demo", "hook_attach(eglSwapBuffers) failed: %d", rc);
        dlclose(egl);
        return false;
    }
    api->log(SL_LOG_INFO, "demo", "hooked eglSwapBuffers at %p -> hook %p (original %p)", target,
             reinterpret_cast<void*>(&hook_swap_buffers), original);
    // Keep libEGL mapped for the lifetime of the process; the hook never detaches.
    return true;
}
#endif

int demo_init(const sl_api* api) {
    if (api == nullptr || api->abi_version != SL_ABI_VERSION) {
        return -1;
    }
    g_api = api;

    // Smoke test: just log modules and return a valid descriptor. The optional
    // eglSwapBuffers example hook is disabled by default so importing/bundling
    // the demo mod can never destabilize the render thread.
    api->log(SL_LOG_INFO, "demo", "logging loaded modules; hooking disabled unless built with SURFLOADER_DEMO_HOOK_EGL=ON");
    log_module(api, "libunity.so");
    log_module(api, "libil2cpp.so");
    log_module(api, "libEGL.so");

#ifdef SL_DEMO_HOOK_EGL
    if (!install_frame_hook(api)) {
        api->log(SL_LOG_WARN, "demo", "continuing without the frame hook");
    }
#endif
    return 0;
}

void demo_shutdown() {
#ifdef SL_DEMO_HOOK_EGL
    if (g_api != nullptr) {
        g_api->log(SL_LOG_INFO, "demo", "demo mod shutting down after %llu frames",
                   static_cast<unsigned long long>(g_frames.load()));
    }
#else
    if (g_api != nullptr) {
        g_api->log(SL_LOG_INFO, "demo", "demo mod shutting down");
    }
#endif
}

const sl_mod_descriptor kDescriptor = {
    sizeof(sl_mod_descriptor),
    SL_ABI_VERSION,
    "demo",
    "SurfLoader Demo Mod",
    "1.0.0",
    "SurfLoader",
    &demo_init,
    &demo_shutdown,
};

}  // namespace

extern "C" SL_EXPORT const sl_mod_descriptor* sl_mod_entry(uint32_t host_abi_version) {
    if (host_abi_version != SL_ABI_VERSION) return nullptr;
    return &kDescriptor;
}

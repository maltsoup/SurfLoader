#include "api.h"

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "log.h"
#include "memory.h"
#include "modules.h"
#include "pattern.h"

namespace sl {
namespace {

void api_log(int level, const char* tag, const char* fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    log_vwrite(level, tag, fmt, ap);
    va_end(ap);
}

int api_module_find(const char* module, sl_module_info* out) {
    if (module == nullptr || out == nullptr) return -1;
    Module found;
    if (!find_module(module, &found)) return -1;
    std::memset(out, 0, sizeof(*out));
    out->base = found.base;
    out->size = found.size;
    std::snprintf(out->path, sizeof(out->path), "%s", found.path.c_str());
    return 0;
}

void* api_module_symbol(const char* module, const char* symbol) {
    if (module == nullptr || symbol == nullptr) return nullptr;
    Module found;
    if (!find_module(module, &found)) return nullptr;
    return resolve_symbol(found, symbol);
}

uintptr_t api_scan_pattern(const char* module, const char* pattern) {
    if (module == nullptr || pattern == nullptr) return 0;
    Module found;
    if (!find_module(module, &found)) {
        log_write(SL_LOG_WARN, "api", "scan_pattern: module '%s' is not loaded", module);
        return 0;
    }
    std::vector<PatternByte> compiled;
    if (!compile_pattern(pattern, &compiled)) {
        log_write(SL_LOG_ERROR, "api", "scan_pattern: invalid pattern '%s'", pattern);
        return 0;
    }
    return scan_module_pattern(found, compiled);
}

int api_patch_memory(void* address, const void* bytes, size_t size) {
    return patch_memory(address, bytes, size);
}

int api_hook_attach(void* target, void* replacement, void** original) {
    return hook_attach(target, replacement, original);
}

int api_hook_detach(void* target) {
    return hook_detach(target);
}

const char* api_loader_version() {
    return SL_VERSION;
}

}  // namespace

const sl_api* host_api() {
    static const sl_api kApi = {
        sizeof(sl_api),
        SL_ABI_VERSION,
        &api_log,
        &api_module_find,
        &api_module_symbol,
        &api_scan_pattern,
        &api_patch_memory,
        &api_hook_attach,
        &api_hook_detach,
        &api_loader_version,
    };
    return &kApi;
}

}  // namespace sl

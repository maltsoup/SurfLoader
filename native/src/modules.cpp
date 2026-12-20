#include "modules.h"

#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <sys/auxv.h>

#include <algorithm>
#include <cstring>

namespace sl {
namespace {

std::string basename_of(const std::string& path) {
    size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

int collect_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    auto* modules = static_cast<std::vector<Module>*>(data);
    if (info == nullptr) return 0;

    Module module;
    module.path = info->dlpi_name != nullptr ? info->dlpi_name : "";
    if (module.path.empty()) {
        // The main executable (app_process64) has no useful user-facing name.
        return 0;
    }
    module.name = basename_of(module.path);
    module.base = static_cast<uintptr_t>(info->dlpi_addr);

    uintptr_t image_end = module.base;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& phdr = info->dlpi_phdr[i];
        if (phdr.p_type != PT_LOAD) continue;
        if (phdr.p_memsz == 0) continue;
        uintptr_t start = module.base + static_cast<uintptr_t>(phdr.p_vaddr);
        uintptr_t end = start + static_cast<uintptr_t>(phdr.p_memsz);
        if (end > image_end) image_end = end;

        Segment segment;
        segment.start = start;
        segment.length = static_cast<size_t>(phdr.p_memsz);
        segment.readable = (phdr.p_flags & PF_R) != 0;
        segment.writable = (phdr.p_flags & PF_W) != 0;
        segment.executable = (phdr.p_flags & PF_X) != 0;
        module.segments.push_back(segment);
    }
    module.size = image_end > module.base ? static_cast<size_t>(image_end - module.base) : 0;
    modules->push_back(std::move(module));
    return 0;
}

}  // namespace

std::vector<Module> list_modules() {
    std::vector<Module> modules;
    modules.reserve(256);
    dl_iterate_phdr(collect_callback, &modules);
    return modules;
}

bool find_module(const std::string& name, Module* out) {
    if (name.empty()) return false;
    std::vector<Module> modules = list_modules();
    for (const Module& module : modules) {
        if (module.name == name || module.path == name) {
            if (out != nullptr) *out = module;
            return true;
        }
    }
    return false;
}

void* resolve_symbol(const Module& module, const std::string& symbol) {
    if (symbol.empty()) return nullptr;
    void* handle = nullptr;
    if (!module.path.empty()) {
        handle = dlopen(module.path.c_str(), RTLD_NOLOAD | RTLD_NOW);
    }
    if (handle == nullptr && !module.name.empty()) {
        handle = dlopen(module.name.c_str(), RTLD_NOLOAD | RTLD_NOW);
    }
    if (handle == nullptr) return nullptr;
    void* address = dlsym(handle, symbol.c_str());
    dlclose(handle);
    return address;
}

}  // namespace sl

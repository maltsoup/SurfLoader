#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace sl {

struct Segment {
    uintptr_t start = 0;
    size_t length = 0;
    bool readable = false;
    bool writable = false;
    bool executable = false;
};

struct Module {
    std::string name;  // basename, e.g. "libil2cpp.so"
    std::string path;  // full path from dl_iterate_phdr
    uintptr_t base = 0;
    size_t size = 0;
    std::vector<Segment> segments;
};

std::vector<Module> list_modules();
bool find_module(const std::string& name, Module* out);
void* resolve_symbol(const Module& module, const std::string& symbol);

}  // namespace sl

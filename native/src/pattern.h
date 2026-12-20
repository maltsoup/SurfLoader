#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "modules.h"

namespace sl {

struct PatternByte {
    uint8_t value = 0;
    uint8_t mask = 0;  // bit set means "this bit must match value"
};

bool compile_pattern(const char* text, std::vector<PatternByte>* out);
uintptr_t scan_module_pattern(const Module& module, const std::vector<PatternByte>& pattern);

}  // namespace sl

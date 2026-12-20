#pragma once

#include <cstddef>

namespace sl {

// Writes to executable memory and restores RX permissions. Returns 0 or -1.
int patch_memory(void* address, const void* bytes, size_t size);

// Thin wrappers around Dobby. Return 0 on success, non-zero on failure.
int hook_attach(void* target, void* replacement, void** original);
int hook_detach(void* target);

}  // namespace sl

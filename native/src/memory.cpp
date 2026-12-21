#include "memory.h"

#include <dobby.h>
#include <sys/mman.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstring>

#include "log.h"
#include "surfloader/abi.h"

namespace sl {

int patch_memory(void* address, const void* bytes, size_t size) {
    if (address == nullptr || bytes == nullptr || size == 0) {
        errno = EINVAL;
        return -1;
    }

    const long page_size_raw = sysconf(_SC_PAGESIZE);
    if (page_size_raw <= 0) {
        errno = EINVAL;
        return -1;
    }
    const uintptr_t page_size = static_cast<uintptr_t>(page_size_raw);
    const uintptr_t start = reinterpret_cast<uintptr_t>(address) & ~(page_size - 1);
    const uintptr_t address_value = reinterpret_cast<uintptr_t>(address);
    if (address_value > UINTPTR_MAX - size) {
        errno = EOVERFLOW;
        return -1;
    }
    const uintptr_t end = (address_value + size + page_size - 1) & ~(page_size - 1);
    if (end <= start) {
        errno = EINVAL;
        return -1;
    }
    const size_t length = static_cast<size_t>(end - start);

    int saved_errno = 0;
    if (mprotect(reinterpret_cast<void*>(start), length, PROT_READ | PROT_WRITE) != 0) {
        saved_errno = errno;
        if (mprotect(reinterpret_cast<void*>(start), length, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
            log_write(SL_LOG_ERROR, "memory", "mprotect(RW) at %p len %zu failed: %s", address, length,
                      strerror(saved_errno));
            errno = saved_errno;
            return -1;
        }
    }

    memcpy(address, bytes, size);
    __builtin___clear_cache(reinterpret_cast<char*>(address), reinterpret_cast<char*>(address) + size);

    if (mprotect(reinterpret_cast<void*>(start), length, PROT_READ | PROT_EXEC) != 0) {
        saved_errno = errno;
        log_write(SL_LOG_ERROR, "memory", "mprotect(RX) at %p len %zu failed: %s", address, length,
                  strerror(saved_errno));
        errno = saved_errno;
        return -1;
    }
    return 0;
}

int hook_attach(void* target, void* replacement, void** original) {
    if (target == nullptr || replacement == nullptr) return -1;
    void* local_trampoline = nullptr;
    void** output = original != nullptr ? original : &local_trampoline;
    const int rc = DobbyHook(target, replacement, output);
    if (rc != 0) {
        log_write(SL_LOG_ERROR, "hook", "DobbyHook(%p) failed: %d (errno=%d)", target, rc, errno);
        return -1;
    }
    // Dobby returns a negative error code or 0 depending on version. Verify a
    // trampoline was actually produced before reporting success.
    if (*output == nullptr) {
        log_write(SL_LOG_ERROR, "hook", "DobbyHook(%p) returned no trampoline", target);
        return -1;
    }
    return 0;
}

int hook_detach(void* target) {
    if (target == nullptr) return -1;
    return DobbyDestroy(target) == 0 ? 0 : -1;
}

}  // namespace sl

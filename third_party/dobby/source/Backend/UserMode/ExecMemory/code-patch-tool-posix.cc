#include "dobby/dobby_internal.h"

#include <unistd.h>
#include <sys/mman.h>
#include <string.h>

#if !defined(__APPLE__)
PUBLIC int DobbyCodePatch(void *address, uint8_t *buffer, uint32_t buffer_size) {
#if defined(__ANDROID__) || defined(__linux__)
  if (address == NULL || buffer == NULL || buffer_size == 0)
    return -1;

  int page_size = (int)sysconf(_SC_PAGESIZE);
  if (page_size <= 0)
    return -1;

  uintptr_t patch_page = ALIGN_FLOOR(address, page_size);
  uintptr_t patch_end_page = ALIGN_FLOOR((uintptr_t)address + buffer_size, page_size);
  if (patch_end_page < patch_page)
    return -1;
  size_t patch_length = (size_t)(patch_end_page - patch_page) + (size_t)page_size;

  // Keep the pages executable while patching: the game's own threads may be
  // executing code on the same page (ViewFullyShown / Clicked are hooked while
  // the game main thread is live). Never patch into a page mprotect rejected;
  // doing so would fault immediately on a read-only mapping.
  if (mprotect((void *)patch_page, patch_length, PROT_READ | PROT_WRITE | PROT_EXEC) != 0)
    return -1;

  // patch buffer
  memcpy(address, buffer, buffer_size);

  // restore page permission. If restoring fails the patch is still applied and
  // functional, so only log-worthy; do not report failure after modifying code.
  mprotect((void *)patch_page, patch_length, PROT_READ | PROT_EXEC);

  addr_t clear_start_ = (addr_t)address;
  ClearCache((void *)clear_start_, (void *)(clear_start_ + buffer_size));
#endif
  return 0;
}

#endif

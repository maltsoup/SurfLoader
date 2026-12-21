/*
 * SurfLoader native mod ABI.
 *
 * A mod is an arm64-v8a shared object exporting `sl_mod_entry`. The loader
 * resolves that symbol, validates the descriptor, and calls `init` once with
 * a pointer to the host API. Everything is plain C so mods can be written in
 * C or C++ without sharing a C++ runtime with the loader.
 */
#ifndef SURFLOADER_ABI_H
#define SURFLOADER_ABI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define SL_ABI_VERSION 1u
#define SL_MOD_ENTRY_SYMBOL "sl_mod_entry"
#define SL_VERSION "0.1.10"

#if defined(__GNUC__) || defined(__clang__)
#define SL_EXPORT __attribute__((visibility("default")))
#define SL_PRINTF(a, b) __attribute__((format(printf, a, b)))
#else
#define SL_EXPORT
#define SL_PRINTF(a, b)
#endif

enum sl_log_level {
    SL_LOG_DEBUG = 0,
    SL_LOG_INFO = 1,
    SL_LOG_WARN = 2,
    SL_LOG_ERROR = 3,
};

/* Information about a loaded ELF module. `path` is NUL terminated. */
typedef struct sl_module_info {
    uintptr_t base;
    size_t size;
    char path[256];
} sl_module_info;

typedef void (*sl_log_fn)(int level, const char* tag, const char* fmt, ...) SL_PRINTF(3, 4);

/*
 * Host API passed to every mod. Always check `abi_version` and use
 * `struct_size` before reading fields added in newer loader versions.
 *
 * Thread-safety:
 *   - log: safe from any thread.
 *   - module_find / module_symbol / scan_pattern: safe from any thread.
 *   - patch_memory: safe if callers serialize their own patches.
 *   - hook_attach / hook_detach: safe if callers serialize hook changes.
 */
typedef struct sl_api {
    uint32_t struct_size; /* sizeof(sl_api) for the host that built this struct */
    uint32_t abi_version;

    /* Logs to logcat and <data>/surfloader/loader.log. */
    sl_log_fn log;

    /*
     * Finds a loaded module by basename (e.g. "libil2cpp.so") or full path.
     * Returns 0 on success, -1 when the module is not loaded.
     */
    int (*module_find)(const char* module, sl_module_info* out);

    /* Resolves an exported dynamic symbol from a loaded module, or NULL. */
    void* (*module_symbol)(const char* module, const char* symbol);

    /*
     * Scans readable PT_LOAD segments of a loaded module for a byte pattern.
     * Pattern syntax: whitespace-separated hex bytes, "?" / "??" wildcards,
     * and single-nibble wildcards such as "4?" or "?C".
     * Returns the first match address, or 0 if none was found.
     */
    uintptr_t (*scan_pattern)(const char* module, const char* pattern);

    /*
     * Writes bytes into executable memory. The region is temporarily made
     * writable, the instruction cache is flushed, and RX is restored.
     * Returns 0 on success, -1 on failure (errno is preserved).
     */
    int (*patch_memory)(void* address, const void* bytes, size_t size);

    /*
     * Installs an inline hook (ARM64). `replacement` is the new function and
     * `*original` receives a callable trampoline to the original code.
     * Returns 0 on success, non-zero on failure.
     */
    int (*hook_attach)(void* target, void* replacement, void** original);

    /* Removes a hook previously installed with hook_attach. */
    int (*hook_detach)(void* target);

    /* Loader version string, e.g. "0.1.0". */
    const char* (*loader_version)(void);
} sl_api;

/* Descriptor returned by a mod's sl_mod_entry(). */
typedef struct sl_mod_descriptor {
    uint32_t struct_size; /* sizeof(sl_mod_descriptor) */
    uint32_t abi_version;
    const char* id;       /* unique, lowercase, e.g. "demo" */
    const char* name;     /* human readable */
    const char* version;
    const char* author;

    /* Called once on the loader thread after game libraries are mapped. Return 0 on success. */
    int (*init)(const sl_api* api);

    /* Optional; called only if the loader ever shuts down cleanly. */
    void (*shutdown)(void);
} sl_mod_descriptor;

typedef const sl_mod_descriptor* (*sl_mod_entry_fn)(uint32_t host_abi_version);

#ifdef __cplusplus
}
#endif

#endif /* SURFLOADER_ABI_H */

# Writing SurfLoader mods

A mod is an `arm64-v8a` ELF shared library that exports one C symbol:

```c
const sl_mod_descriptor* sl_mod_entry(uint32_t host_abi_version);
```

All definitions live in [`native/include/surfloader/abi.h`](../native/include/surfloader/abi.h).
The ABI is plain C so mods can be written in C or C++ and do not share a C++
runtime with the loader.

## Lifecycle

1. The loader thread waits until the game's native libraries are mapped
   (`libunity.so` / `libil2cpp.so` by default; see `loader.conf` in
   [ARCHITECTURE.md](ARCHITECTURE.md)).
2. For each mod it calls `dlopen(..., RTLD_NOW | RTLD_GLOBAL)` and resolves
   `sl_mod_entry`.
3. `sl_mod_entry(host_abi_version)` must return a descriptor with
   `abi_version == SL_ABI_VERSION` (1). Returning `NULL` skips the mod.
4. The loader validates `struct_size` and `abi_version`, then calls
   `descriptor->init(api)` once on the loader thread.
   Return `0` for success. Non-zero marks the mod failed; its code stays
   mapped so any hooks it installed remain valid.
5. `shutdown` is optional and only called if the loader ever shuts down.

`init` runs on a loader-owned thread attached to the JVM; it must not block
indefinitely (hooks installed by the mod run on the game's own threads later).
Do not call `System.load*` or game Java methods that depend on the activity
having started yet — wait for or hook native entry points instead.

Every loaded mod (with its descriptor `name`, `version`, `author`, and whether
`init` returned `0`) is listed in the in-game **MODS** panel, which opens from
a native **MODS** button cloned from the game's own bottom-bar button on the
home screen. The panel itself is an Android dark dialog in the game's
yellow/orange/black style; it does not modify Unity's UI hierarchy beyond
adding that cloned button.

## Minimal mod

```c
#include <surfloader/abi.h>

static const sl_api* g_api;

static int my_init(const sl_api* api) {
    if (api == nullptr || api->abi_version != SL_ABI_VERSION) return -1;
    g_api = api;
    api->log(SL_LOG_INFO, "mymod", "loaded, loader %s", api->loader_version());
    return 0;
}

static const sl_mod_descriptor kDesc = {
    sizeof(sl_mod_descriptor),
    SL_ABI_VERSION,
    "mymod",              /* unique lowercase id */
    "My Mod",             /* display name */
    "1.0.0",
    "author",
    my_init,
    nullptr,              /* optional shutdown */
};

extern "C" SL_EXPORT const sl_mod_descriptor* sl_mod_entry(uint32_t host_abi_version) {
    return host_abi_version == SL_ABI_VERSION ? &kDesc : nullptr;
}
```

Compile with the NDK for Android 26+ and 16 KB page alignment, for example:

```bash
$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++ \
  -shared -fPIC -fvisibility=hidden -O2 \
  -I native/include \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -o libmymod.so my_mod.cpp
```

The mod does not need to link any loader library.

## Host API (`sl_api`)

Always check `api->abi_version` and use `api->struct_size` before reading
fields that may be added in future loader versions.

| Function | Purpose |
| --- | --- |
| `log(level, tag, fmt, ...)` | printf-style logging to logcat (`SurfLoader`) and `<data>/surfloader/loader.log`. Levels: `SL_LOG_DEBUG/INFO/WARN/ERROR`. Thread-safe. |
| `module_find(name, &info)` | Finds a loaded ELF module by basename (`"libil2cpp.so"`) or path. Fills `base`, `size`, `path[256]`. Returns `0` on success, `-1` if absent. |
| `module_symbol(module, symbol)` | Resolves an exported dynamic symbol via the module's dynamic table. Returns address or `NULL`. |
| `scan_pattern(module, pattern)` | Scans readable `PT_LOAD` segments of a loaded module. Pattern syntax: whitespace-separated hex bytes, `?`/`??` wildcards, and nibble wildcards such as `4?` or `?C`. Returns first match address or `0`. AArch64 instructions are 4 bytes; `scan_pattern` returns the start of the first matching byte sequence. |
| `patch_memory(address, bytes, size)` | Temporarily makes the page writable, writes bytes, flushes the instruction cache, and restores RX. Returns `0` on success, `-1` on failure. Serialize your own patches. |
| `hook_attach(target, replacement, &original)` | Installs an inline hook (vendored Dobby, ARM64) and returns a callable trampoline in `original`. Returns `0` on success. Serialize hook changes. |
| `hook_detach(target)` | Removes a previously attached hook. |
| `loader_version()` | Returns the loader version string, e.g. `"0.1.0"`. |

`module_find`, `module_symbol`, and `scan_pattern` are safe from any thread.
`patch_memory` and `hook_attach`/`hook_detach` should be serialized by callers.

## Shipping mods

### Embedded (recommended)

The manager bundles only `libsurfloader.so` by default; no mods are embedded
unless you opt in. Mod sources are:

- any `libslmod_*.so` present in `dist/bundled-mods/arm64-v8a/` when the
  manager is built (none by default);
- mods imported in the app (Settings → Stock APK & Mods);
- the example mod `dist/arm64-v8a/libslmod_demo.so` only via explicit
  `--mod`/import (it is never bundled automatically).

All embedded mods are repacked under `lib/arm64-v8a/` (uncompressed, 16 KB
aligned). File naming rule:

| Input file | APK entry |
| --- | --- |
| `libfoo.so` | `lib/arm64-v8a/libslmod_foo.so` |
| `foo.so` | `lib/arm64-v8a/libslmod_foo.so` |
| `libslmod_foo.so` | `lib/arm64-v8a/libslmod_foo.so` |

Names must end in `.so`, use only letters, digits, `.`, `_`, `-` in the app
import path, and must not collide with another embedded mod or with
`libsurfloader.so`. The manager validates that each mod is an AArch64 ELF.

To ship a new bundled mod and package it into the manager at build time,
place it at `dist/bundled-mods/arm64-v8a/libslmod_<name>.so` and rerun
`./scripts/build_manager.sh`, then rebuild the patched game APK from the
cached stock APK.

### External (best effort)

The loader also opens `<data>/surfloader/mods/*.so` when
`external_mods=true`. On Android 10+ app-data files are generally not
executable under SELinux W^X policies, so `dlopen` there can fail; the loader
logs the failure and continues. Prefer embedded mods for reliability.

## Demo mod

[`native/mods/demo_mod.cpp`](../native/mods/demo_mod.cpp) shows the full
lifecycle: it logs loaded modules and returns a valid descriptor. Its optional
`eglSwapBuffers` inline hook (resolve from `libEGL.so`, `hook_attach`, frame
counter) is compiled out unless the mod is built with
`-DSURFLOADER_DEMO_HOOK_EGL=1` / `SURFLOADER_DEMO_HOOK_EGL=ON`, so importing or
testing the example mod cannot destabilize the render thread. Use it as a
template for hooking Unity/IL2CPP functions once you have identified an address
(via `module_symbol` or `scan_pattern` against `libunity.so` / `libil2cpp.so`).

## Notes and limitations

- The loader/ABI targets **arm64-v8a only**.
- Game updates can move or remove native functions; patterns and hook targets
  may need updating per game version.
- Hooks must be AArch64-safe; Dobby handles typical prologues, but do not hook
  tiny functions or data as code.
- Mods run inside the game process and can crash it. Test in isolation and
  check logcat tag `SurfLoader` plus `<data>/surfloader/loader.log`.

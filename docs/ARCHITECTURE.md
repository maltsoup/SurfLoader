# SurfLoader architecture

This document describes how a patched Subway Surfers APK starts the loader,
the injection layout, patcher internals, and the update/signing model.

## 1. Runtime startup flow

```
Android starts process for com.kiloo.subwaysurf.surfloader
  │
  ├─ ContentProvider instantiation (manifest-declared, before Activity)
  │    dev.surfloader.bootstrap.BootstrapProvider
  │      onCreate() -> ensureLibraryLoaded(): System.loadLibrary("surfloader")
  │        (inside synchronized try/catch(Throwable); failures only log)
  │        └─ Android dlopen()s lib/arm64-v8a/libsurfloader.so
  │             └─ JNI_OnLoad stores JavaVM* for the loader thread
  │      onCreate() -> native start(Context), also inside try/catch(Throwable)
  │        └─ Java_dev_surfloader_bootstrap_BootstrapProvider_start
  │             ├─ sl::ui::init(): caches ModsOverlay class/method
  │             ├─ sl::ui::install(): registers ActivityLifecycleCallbacks
  │             │    (on the main thread, before the game activity starts)
  │             └─ sl::start_loader(): promotes Context to a GlobalRef,
  │                  spawns a detached thread, attaches it to the JVM
  │                  (on that thread: mod load, then ui::install and
  │                   unity_ui::install)
  │
  ├─ (game) Application / Unity activity starts; libunity.so / libil2cpp.so map
  │
  └─ Loader thread (run_loader)
       ├─ queries dataDir / nativeLibraryDir via JNI (android.content.Context)
       ├─ creates <data>/surfloader/ and opens loader.log
       ├─ loads optional <data>/surfloader/loader.conf
       ├─ waits up to wait_timeout_ms for wait_for modules (default:
       │    libunity.so, libil2cpp.so). If none appeared: abort. If some
       │    appeared: warn and continue.
       ├─ dlopen()s <nativeLibraryDir>/libslmod_*.so (embedded mods)
       ├─ dlopen()s <data>/surfloader/mods/*.so (external mods, if enabled)
       ├─ for each mod: dlsym("sl_mod_entry"), validate descriptor/ABI,
       │    call descriptor->init(host_api())
       └─ ui::install(): ensures the ModsOverlay activity tracker exists
          └─ unity_ui::install(): waits for the IL2CPP runtime and game
               assemblies, then hooks the main-menu slice lifecycle and the
               game's SimpleButton.Clicked to clone the MODS button onto the
               home screen only (metadata only; no IL2CPP thread attach)
```

The bootstrap provider is inserted as the **first child of `<application>`**,
so it is constructed before any activity or service. `BootstrapProvider` is
deliberately tiny and only references Android framework classes; it does not
depend on the manager app or any game class. Because manifest package renaming
only rewrites manifest identifiers and never DEX class names, the JNI symbol
stays `Java_dev_surfloader_bootstrap_BootstrapProvider_start`.

Failure policy: the loader never propagates a native crash into the game
process intentionally; `BootstrapProvider.onCreate` lazily loads the native
library and calls `start()` inside `try/catch(Throwable)`, native loader thread
startup is guarded, and `dlopen`/`dlsym`/descriptor/init failures are logged
and skipped. A mod whose `init` returns non-zero or throws stays mapped (so its
hook trampolines remain valid) but is marked uninitialized. No mods are
embedded in patched APKs by default; the example mod's experimental
`eglSwapBuffers` hook is compiled out unless built with
`SURFLOADER_DEMO_HOOK_EGL=ON`.

## 2. Injection layout

| Entry | Compression | Alignment | Notes |
| --- | --- | --- | --- |
| `AndroidManifest.xml` | deflated | n/a | Patched binary AXML |
| `classesN.dex` | deflated | n/a | Bootstrap DEX (`BootstrapProvider`, `ModsOverlay`); `N` is the next free index (`_next_dex_entry` / `nextDexEntry`) |
| `lib/arm64-v8a/libsurfloader.so` | stored | 16 KB | Loader + Dobby |
| `lib/arm64-v8a/libslmod_<name>.so` | stored | 16 KB | Embedded mods |
| `resources.arsc` | stored | 4 bytes | Forced uncompressed if input was deflated; `ResTable_package.name` renamed to the companion package |
| `assets/environments/environment_build.json` | preserved | preserved | `androidApplicationIdentifier` updated to the companion package |
| `assets/google-services-desktop.json` | preserved | preserved | `package_name` updated to the companion package |
| everything else | preserved | preserved/realigned | Signature files removed |

Embedded mod entry naming: a mod file `foo.so` or `libfoo.so` becomes
`lib/arm64-v8a/libslmod_foo.so`; a file already named `libslmod_foo.so` is kept
as-is. Duplicate embedded names are rejected.

Why embedded mods live under `lib/arm64-v8a/`: it is packaged as part of the
APK, and with `android:extractNativeLibs="true"` Android extracts it into the
app's read-only `nativeLibraryDir`, which is executable under Android 10+
SELinux/W^X policies. `<data>/surfloader/mods/*.so` external mods are
supported as best-effort only (app data files are generally not executable).

`extractNativeLibs=true` is forced by both patchers so the native library is
extracted and available to `System.loadLibrary`/`dlopen` on every supported
Android version.

### Resources and packaged identifiers

Renaming only `AndroidManifest.xml` is not sufficient for Unity/SDK code that
calls `Context.getPackageName()` and then resolves resources with
`Resources.getIdentifier(name, type, packageName)`: the lookup is performed
against `ResTable_package.name` in `resources.arsc`, returns `0` when it still
contains the stock package, and Unity's player initialization then calls
`Resources.getString(0)` and crashes with `Resources$NotFoundException`.
Both patchers therefore rewrite the fixed 128-char UTF-16LE package name in the
`RES_TABLE_PACKAGE_TYPE` chunk of `resources.arsc` (same byte length, zero
padded), and keep `assets/environments/environment_build.json` and
`assets/google-services-desktop.json` identifier fields in sync with the new
package. In keep-package mode these transformations are skipped.

## 3. Manifest patching

Both `patcher/manifest.py` (Python) and
`manager/.../patcher/ManifestPatcher.java` perform the same edits on an AXML
DOM:

1. `android:extractNativeLibs="true"` on `<application>`.
2. If renaming the package from `oldPkg` to `newPkg`:
   - `<manifest package>` becomes `newPkg`.
   - Relative component `android:name` values (`.Foo`, or `Foo` without a dot)
     are expanded against `oldPkg` first, so `android:name=".Foo"` becomes
     `oldPkg.Foo` in the DEX namespace (classes are not renamed) while no
     longer depending on the new manifest package for resolution. Expanded
     names like `com.gamepresence.App` are left alone.
   - Component tags covered: `application`, `activity`, `activity-alias`,
     `service`, `receiver`, `provider`, `instrumentation`; plus
     `parentActivityName`, `targetActivity`, `backupAgent`,
     `appComponentFactory`, `manageSpaceActivity`.
   - Declared permissions (`<permission>`, `<permission-group>`,
     `<permission-tree>`) are renamed and all references to them in
     `uses-permission*`/component `permission`, `readPermission`,
     `writePermission` are updated to match. This avoids
     `INSTALL_FAILED_DUPLICATE_PERMISSION` when installed alongside stock.
   - Provider `authorities` (semicolon-separated) are namespaced per
     authority: empty values and `:private` names are preserved; values equal
     to `oldPkg` or starting with `oldPkg.` are rewritten to `newPkg`; other
     non-empty values (including third-party authorities such as Facebook's)
     are prefixed with `newPkg.` so the patched app never conflicts with stock.
   - `taskAffinity` follows the same symbol rewrite (empty values preserved).
     `process` names only rewrite values equal to `oldPkg` or starting with
     `oldPkg:`; `:private` and foreign process names stay as-is.
   - `<instrumentation targetPackage>` and self-referencing
     `<queries><package android:name>` entries.
3. Insert `<provider android:name="dev.surfloader.bootstrap.BootstrapProvider"
   android:authorities="<newPkg>.bootstrap"
   android:exported="false"/>` at index 0 of `<application>` (idempotent: not
   added twice).

The custom AXML implementation parses the string pool (UTF-8 and UTF-16),
resource map, namespace chunks, start/end element, and CDATA, preserving
unknown typed attribute values. On serialization it writes a UTF-8 string
pool, remaps attribute names into the leading resource-map indices using
framework IDs (`name=0x01010003`, `exported=0x01010010`,
`authorities=0x01010018`, `extractNativeLibs=0x010104ea` plus IDs from the
source document), and emits namespace/element chunks. Python and Java
implementations are intentionally parallel (`patcher/axml.py` /
`AxmL.java`).

Package rename is a best-effort compatibility mode: it cannot fix
game-specific code that assumes its own package name (e.g. signature checks,
hardcoded provider URIs in native code, or shared-user IDs).

## 4. Native loader and ABI

Sources are under `native/src/`:

- `jni_entry.cpp` — `JNI_OnLoad`, the bootstrap `start` entry point, and
  `ModsOverlay.nativeListMods()` (returns a snapshot of loaded mods).
- `ui.cpp` / `ui.h` — caches the bootstrap `ModsOverlay` class and calls its
  static `install(Context)`; Java tracks the resumed activity and shows the
  mods dialog from `showPanel()`. `ui::show_panel()` is called from the Unity
  main thread when the native MODS button is tapped.
- `unity_ui.cpp` / `unity_ui.h` — thin IL2CPP bridge built on the public
  `il2cpp_*` exports resolved from the mapped `libil2cpp.so`. The loader thread
  only resolves metadata (it never attaches to IL2CPP and never invokes
  managed code; attaching during `il2cpp_init()` crashed the game on launch)
  and waits for the game assemblies to register. It then hooks the main-menu
  slice lifecycle (`ViewFullyShown` / `OnDestroy`) and `SimpleButton.Clicked`
  with Dobby. Every hooked method wrapper forwards the real
  `(this, const MethodInfo*)` ABI to its own original trampoline, so the
  original implementation always runs with the right arguments. When the home
  screen is fully shown, on the game's own main thread, it finds the game's
  Missions bottom-bar `SimpleButton` via `Object.FindObjectsOfType`, clones it
  with `Object.Instantiate`, parents the clone at the top-right above the
  bottom bar, clears the cloned click delegate, relabels it `MODS`, and pins
  it with an IL2CPP GC handle. Every `il2cpp_runtime_invoke` argument array
  holds pointers to argument storage (`&object`, `&string`, `&bool`, `&value`)
  because the generated invoker dereferences each slot; passing object
  pointers directly made the invoker read garbage and crashed in v0.1.7–v0.1.9.
  Clicks on the cloned button are intercepted before the game's original
  handler and open the mods dialog. Because the clone lives under the
  home-screen slice hierarchy it is fixed in place and hidden automatically on
  other screens. All IL2CPP calls are guarded and logged, including managed
  exception text via `il2cpp_format_exception`.
- `loader.cpp` — loader thread, game-library wait, embedded/external mod scan,
  descriptor validation, init invocation.
- `api.cpp` / `api.h` — `sl_api` host table exposed to mods.
- `modules.cpp` — loaded module discovery/parsing (base/size/path from
  `/proc/self/maps`), symbol resolution.
- `pattern.cpp` — byte-pattern scanner over readable `PT_LOAD` segments
  (`??`/`?` and nibble wildcards like `4?`).
- `memory.cpp` — `mprotect`-based write primitive with icache flush and RX
  restoration.
- `config.cpp` — `loader.conf` parser.
- `log.cpp` — logcat + file logger (`<data>/surfloader/loader.log`).

Public mod ABI is `native/include/surfloader/abi.h` (ABI version 1):
mods export `const sl_mod_descriptor* sl_mod_entry(uint32_t host_abi_version)`
and provide `init(const sl_api*)`. The `sl_api` table provides `log`,
`module_find`, `module_symbol`, `scan_pattern`, `patch_memory`,
`hook_attach`, `hook_detach`, `loader_version`. Hook and memory primitives
use vendored Dobby under `third_party/dobby` (see §7).

### Loader configuration

Optional `<data>/surfloader/loader.conf` (`key=value`, `#` comments):

| Key | Default | Meaning |
| --- | --- | --- |
| `wait_for` | `libunity.so,libil2cpp.so` | Comma-separated module basenames to wait for |
| `wait_timeout_ms` | `20000` | Wait timeout (0–120000 ms) |
| `external_mods` | `true` | Load `<data>/surfloader/mods/*.so` |
| `logcat` | `true` | Mirror logs to logcat tag `SurfLoader` |
| `log_level` | `info` | `debug`, `info`, `warn`, `error` |

If all `wait_for` modules are missing at timeout, mods are not loaded. If
only some are missing, the loader warns and proceeds.

## 5. Patcher implementations

Two parallel implementations exist:

- **Desktop** `patcher/surfpatcher.py` + `axml.py` + `manifest.py`:
  stdlib `zipfile` repack (skips stale signatures, stores `.arsc` and injected
  libs), `zipalign -f -P 16 4`, then `apksigner sign` (v1/v2/v3) with a
  JKS/PKCS12 keystore (optionally generated with `keytool`).
- **On-device** `manager/app/src/main/java/dev/surfloader/manager/patcher/`:
  pure Java (no Android framework imports in `Axml`, `ManifestPatcher`,
  `ApkPatcher`, `SigningIdentity`, `ApkSignerUtil`), unit-testable on the JVM.
  Repacking uses Android's `com.android.zipflinger`:
  - builds the output from an empty ZIP, streaming unchanged entries through
    `ZipSource` with `COMPRESSION_NO_CHANGE`;
  - drops old manifest/signature files and every `lib/` entry outside
    `lib/arm64-v8a/` (arm64-only companion APK; a real universal stock APK
    shrinks from ~278 MB to ~235 MB);
  - stores and 4-byte aligns `resources.arsc` (recompresses if the input had
    it deflated);
  - stores injected `.so` files with 16 KB alignment (`Source.align(16384)`),
    matching `zipalign -P 16`;
  - deflates the patched manifest and bootstrap dex at level 6;
  - signs with `com.android.apksig` v1 + v2 + v3.

Shared validation: both patchers require `AndroidManifest.xml`, `classes.dex`,
and at least one `lib/arm64-v8a/` entry; reject APKs already containing
`libsurfloader.so`/`libslmod_*`, or the bootstrap provider; validate injected
mods are AArch64 ELF shared objects and the bootstrap is a DEX; reject
duplicate embedded mod names and invalid package names. The manager app stamps
default companion package `<stock>.surfloader`; the desktop patcher allows
`--keep-package` and `--package <name>`.

The manager also carries pure-Java stock-source helpers in
`manager/app/src/main/java/dev/surfloader/manager/updater/`:
`StockApkSource` (APKPure app metadata API with direct-endpoint fallback,
redirect handling, atomic
`.part` download, HTML/truncation rejection), `StockApkValidator` (package
`com.kiloo.subwaysurf`, `classes.dex`, arm64 Unity libs, not already patched),
and `StockCache` (private cache path + metadata in `PreferenceManager`).

## 6. Signing and update flow

The manager is a fork of `revenge-mod/revenge-manager` (v1.3.2, OSL-3.0;
license kept at `manager/LICENSE`). The upstream Discord pipeline (splits,
LSPatch, Discord version API, customizations) was removed and replaced by
SurfLoader's pipeline while keeping Revenge Manager's Compose/Voyager/Koin
app structure.

Installer steps (`installer/step/StepRunner.kt`, shown as groups in
`InstallerScreen`):

1. **Download group**
   - `ResolveStockStep`: ask `StockApkSource.resolveLatest()` for the latest
     Subway Surfers APK metadata. If the lookup fails and a valid stock APK is
     cached, fall back to it.
   - `DownloadStockStep`: mark `Cached` when the cached APK manifest version
     matches the advertised version; otherwise stream the APK to a temp file
     with progress, validate it, and move it into `<files>/stock/stock.apk`.
   - `StageLoaderStep` (UI group Patching): copy bundled assets
     (`arm64-v8a/libsurfloader.so`, `bootstrap.dex`, all
     `arm64-v8a/libslmod_*.so`) from the manager APK and append imported mods
     from `<files>/mods/*.so`; validate each as arm64 ELF / DEX.
2. **Patching group**
   - `PatchApkStep`: run `ApkPatcher.patch(...)` with the configured generated
     package name (default `com.kiloo.subwaysurf.surfloader`) into a
     per-run `<cache>/installer/patched/unsigned.apk`.
   - `SignApkStep`: load or create the persistent RSA-2048 key at
     `<files>/signing/signing.p12` + `signing.pass` (BouncyCastle PKCS#12,
     atomic temp-file writes), sign v1 + v2 + v3 with
     `com.android.apksig.ApkSigner`, record the certificate SHA-256 fingerprint.
   - `VerifyApkStep`: `ApkVerifier` must report a valid signature; re-open the
     signed APK and check the bootstrap provider, package ID, bootstrap DEX,
     loader, embedded mods, and absence of non-arm64 `lib/` entries.
3. **Installing group**
   - `InstallStep`: check "Install unknown apps" for the manager, then use
     `SessionInstaller` (default) or `ShizukuInstaller`.
     `SessionInstaller` opens one `PackageInstaller.Session`
     (`MODE_FULL_INSTALL`, `INSTALL_SCENARIO_FAST`) and streams the single
     patched APK as `base.apk`. Status comes back to `InstallService`, which
     launches the pending-user-action confirmation or reports errors to
     `InstallerScreen`.

The same signing key and package ID are reused across rebuilds, so
`PackageInstaller` treats a rebuilt APK as an in-place update. Replacing the
cached stock APK resets the recorded patched version metadata.
`WorkManager`'s `UpdateWorker` periodically calls `StockApkSource.resolveLatest()`
and notifies through `UpdateBroadcastReceiver` if the advertised version is
newer than the installed companion package.

Home (`HomeScreen` / `HomeViewModel`) mirrors upstream Revenge Manager: icon,
app name, installed/latest version, Install/Update button, Launch/Info/Uninstall
actions, and the SurfLoader GitHub commit feed. Manual Import stock APK / Import
mod (.so) fallbacks live under Settings → Stock APK & Mods (`ImportsScreen` /
`ImportsViewModel`). Debug builds expose logs from `InstallerScreen`. Developer
settings allow changing the patched package name and allowing downgrades.

## 7. Vendored Dobby

`third_party/dobby` is included to provide ARM64 inline hooking used by
`sl_api.hook_attach`. It was patched locally to compile with NDK r27/clang and
arm64:

- `ProcessRuntime.cc`: use `a.start()`/`b.start()` and `module.base`.
- `Plugin.SymbolResolver=OFF` in `native/CMakeLists.txt` (upstream ELF symbol
  resolver does not compile against NDK r27 and is unused).
- `common/os_arch_features.h`: direct `mprotect` instead of `OSMemory`.
- `closure_bridge_arm64.asm` / `closure_trampoline_arm64.asm`: ELF
  `adrp`/`:lo12:` and `ldr ... =symbol` addressing under non-Apple assemblers.
- Removed missing `"core/arch/Cpu.h"` include in `code-patch-tool-posix.cc`.

Loader and demo mod are linked with `-Wl,-z,max-page-size=16384` and
`-Wl,-z,common-page-size=16384`; `scripts/build_native.sh` checks the resulting
LOAD alignment is at least 0x4000.

## 8. Manager app structure

`manager/` is a source fork of `revenge-mod/revenge-manager` (HEAD `af6377d`,
v1.3.2, OSL-3.0):

- `ManagerApplication.kt` — Koin startup (`managerModule`, `viewModelModule`,
  `repositoryModule`), notification channel, periodic WorkManager enqueue.
- `ui/activity/MainActivity.kt` — Compose entry; opens Home or, from an update
  notification action, `InstallerScreen`.
- `ui/screen/home/HomeScreen.kt` + `ui/viewmodel/home/HomeViewModel.kt` —
  version status, install/update trigger, manual stock/mod import, cached
  stock info, companion app launch/info/uninstall, refresh.
- `ui/screen/installer/*` + `ui/viewmodel/installer/*` — Revenge Manager's
  step-group installer UI (progress, cancel/back warning, retry dialog, log
  viewer, share logs, clear cache).
- `installer/step/**` — `StepRunner` and the seven SurfLoader steps described
  above (`CachedStep` marks cached downloads in the UI).
- `installer/session/*`, `installer/shizuku/*` — PackageInstaller session
  service and Shizuku installer (both install the single patched APK).
- `ui/screen/settings/*` — Appearance (theme/dynamic color via Revenge UI),
  Advanced (update interval, install method, auto clear cache, clear cache),
  Developer (patched package name, allow downgrade; unlocked by tapping About
  version 10 times).
- `ui/screen/about/*`, `ui/screen/libraries/*` — credits retained for Revenge
  Manager and its developers, fork notice + upstream GitHub link, OSS
  licenses.
- `domain/manager/PreferenceManager.kt` — trimmed Revenge preferences plus
  cached stock version and patched metadata.
- `domain/repository/StockRepository.kt` — coroutine wrapper around
  `StockApkSource.resolveLatest()`.
- `updater/*`, `updatechecker/*` — stock APK source/validator/cache and
  WorkManager update notification.
- `patcher/*` — pure-Java AXML/manifest/APK patcher, signing identity, apksig
  wrapper (`ApkPatcher`, `ManifestPatcher`, `Axml`, `SigningIdentity`,
  `ApkSignerUtil`).

Assets are staged by the Gradle `Sync` task `syncLoaderAssets` from `../dist`
into `build/generated/loaderAssets`: `bootstrap.dex`,
`arm64-v8a/libsurfloader.so`, and every `arm64-v8a/libslmod_*.so` (so
`dist/surfloader-manager.apk` is never embedded). The manager targets
`arm64-v8a` only and excludes other ABIs from its own APK. The app's
`targetSdk`/`compileSdk` is 34 and `minSdk` is 28 (matching Revenge Manager).

## 9. Test coverage

- `tests/test_axml.py` — parse/round-trip/determinism on real aapt2 manifest
  fixture, typed values/CDATA, malformed inputs.
- `tests/test_artifacts.py` — bootstrap DEX is valid DEX 037 and contains
  `ModsOverlay`/`nativeListMods`/`showPanel`; `libsurfloader.so` exports the
  bootstrap and overlay JNI entry points and embeds the IL2CPP UI bridge
  symbols/strings (`MainMenuSlice`, `SimpleButton`, `ViewFullyShown`,
  `SurfLoaderModsButton`).
- `tests/test_manifest.py` — provider insertion/order/attributes,
  `extractNativeLibs`, rename of relative components, permissions and
  references, authorities, taskAffinity/process, `<queries>`,
  instrumentation, keep-package no-op, error cases.
- `tests/test_patcher.py` — synthetic stock APK repack: dex numbering, stored
  libs, arm64-only filtering, `resources.arsc` stored, signature stripping,
  keep/explicit package, default/no mods, invalid inputs, duplicate mods,
  zipalign 16 KB check, `aapt2 dump xmltree` check, signed output verified by
  `apksigner`.
- `manager/app/src/test/java/...`: `AxmlTest`, `ManifestPatcherTest`,
  `ApkPatcherTest` (repack + Apache-2.0 apksig verification of v1/v2/v3 +
  zipalign check), `StockApkSourceTest` (local socket HTTP server: redirects,
  filename version parsing, HTML/truncated rejection, atomic download),
  `RealStockApkIntegrationTest` (opt-in via
  `-Psurfloader.realStock=/path/to/stock.apk`, verified against Subway
  Surfers 3.73.1: manifest patch/provider, arm64-only output, v2/v3 signature).

Still unverified: live Subway Surfers boot timing against Unity's native load
order, actual game anti-tamper/integrity behavior, real-device
PackageInstaller/Shizuku behavior on OEM ROMs, 16 KB page devices, and runtime
behavior of BouncyCastle/apksig/zipflinger/Koin/Compose on Android (all are
JVM-tested only; the fork's UI has not been run on a device/emulator in this
environment).

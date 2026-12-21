# SurfLoader

A native mod loader + manager for **Subway Surfers** on Android **arm64-v8a**
(`com.kiloo.subwaysurf`).

The manager app is a **fork of
[`revenge-mod/revenge-manager`](https://github.com/revenge-mod/revenge-manager)**
(v1.3.2, Open Software License 3.0; see `manager/LICENSE`), adapted from a
Discord/Revenge manager into a one-tap SurfLoader manager. It keeps Revenge
Manager's Compose/Voyager/Koin UI (including the Home layout and repository
commit feed), installer step view, settings, log viewer, Shizuku support, and
WorkManager update checker.

One-tap flow (Home → **Install / Update**):

1. Resolve the latest stock Subway Surfers APK from APKPure's app metadata API
   (`https://api.pureapk.com/m/v3/cms/app_version?hl=en-US&package_name=com.kiloo.subwaysurf`),
   selecting the signed arm64 APK link; if that fails it falls back to
   `https://d.apkpure.com/b/APK/com.kiloo.subwaysurf?version=latest`.
2. Reuse the cached stock APK when its manifest version already matches;
   otherwise download it atomically and validate it (package
   `com.kiloo.subwaysurf`, `classes.dex`, `lib/arm64-v8a/` with
   `libunity.so`/`libil2cpp.so`).
3. Repack it with the SurfLoader bootstrap DEX, `libsurfloader.so`, and
   bundled/imported mods (no mods are bundled by default); drop non-arm64
   native libraries; patch the manifest to install side-by-side as
   `com.kiloo.subwaysurf.surfloader`.
4. Sign with the persistent on-device RSA key (v1 + v2 + v3), verify the
   output, and hand it to `PackageInstaller` (or Shizuku). If **Install
   unknown apps** permission is missing, the installer opens the system
   settings screen for SurfLoader Manager, waits for you to allow it, and
   then continues the same install automatically.

Manual **Import stock APK** and **Import mod (.so)** remain available under
**Settings → Stock APK & Mods** as offline/fallback paths. The stock APK cache is private to the manager and
never uploaded.

The repository ships **no game code or assets**. Use only APKs you legally
obtained.

> **Status:** the native loader, loader ABI, example mod, bootstrap DEX,
> desktop patcher, forked manager patcher/signing flow, and unit/integration
> tests build and pass against synthetic APKs and a real Subway Surfers 3.73.1
> stock APK. The patched game launches on-device after the `resources.arsc`
> package-name fix in v0.1.5. In v0.1.6 the in-game **MODS** button/panel
> launched on-device (the button was a custom Android overlay). v0.1.7
> replaces it with a native Unity button cloned from the game's own bottom
> bar, visible only on the home screen. v0.1.8 fixes the crash at the end of
> startup where the shared hook trampoline for the main-menu slice family
> invoked the wrong slice's `ViewFullyShown`/`OnDestroy`; each hooked slice
> method now has its own trampoline. v0.1.9 removes the loader thread's
> `il2cpp_thread_attach` call (attaching during `il2cpp_init()` crashed the
> game at launch), pins the cloned button with an IL2CPP GC handle, forwards
> the real `(this, MethodInfo*)` ABI to every hooked original, and logs every
> stage plus any managed exception to `SurfLoader`/`logcat` so a remaining
> device-side failure can be pinpointed. v0.1.10 fixes the actual crash in
> `unity_ui.cpp`: every `il2cpp_runtime_invoke` argument array now holds
> pointers to argument storage (`&object`, `&string`, `&bool`, ...) instead of
> passing object pointers directly, which the generated invoker dereferenced
> as garbage and crashed when the home-screen MODS button was created. It also
> hardens the vendored Dobby patch path (`mprotect` failure checks and
> build-error handling) and stops running the game's original click handler
> for the cloned MODS button. It is built and statically verified and still
> needs a live-device smoke test.
> See [Limitations](#limitations-and-caveats) and
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). If the patched game still
> crashes on launch, capture `adb logcat -s SurfLoader` (and
> `adb logcat -b crash`) plus
> `data/data/com.kiloo.subwaysurf.surfloader/surfloader/logs/loader.log` so
> the root cause can be confirmed. Install the new manager, then tap
> **Install / Update** before launching the patched game so it is repacked
> with the new loader.

## Repository layout

```
SurfLoader/
├── native/                 Native loader (libsurfloader.so) + example demo mod
│   ├── include/surfloader/abi.h   Public mod ABI v1
│   ├── src/                JNI entry, loader thread, module/pattern/memory APIs,
│   │                       IL2CPP home-screen UI bridge (unity_ui.cpp)
│   ├── mods/demo_mod.cpp   Explicit example mod (EGL hook off by default)
│   └── CMakeLists.txt
├── third_party/dobby/      Vendored Dobby (ARM64 inline hooking), locally patched for NDK r27
├── bootstrap/              Java source for the bootstrap ContentProvider + in-game ModsOverlay
├── patcher/                Desktop Python patcher (AXML/manifest/zip/zipalign/apksigner)
├── manager/                Fork of revenge-mod/revenge-manager (Compose UI) +
│                           pure-Java patcher/updater modules, in-tree OSL-3.0 LICENSE
├── scripts/                build_all.sh, build_native.sh, build_bootstrap.sh, build_manager.sh
├── tests/                  Python tests + real AXML fixtures
├── docs/                   ARCHITECTURE.md, MODDING.md
└── dist/                   Built artifacts consumed by the patcher/manager
    ├── bootstrap.dex
    ├── arm64-v8a/libsurfloader.so
    ├── arm64-v8a/libslmod_demo.so   (import-only example; not bundled)
    ├── bundled-mods/arm64-v8a/      (optional mods bundled into the manager)
    └── surfloader-manager.apk (built by scripts/build_manager.sh)
```

## How injection works

The patched APK is rebuilt (not a split/overlay), signed with v1 + v2 + v3,
and differs from the stock APK only by:

| Change | Purpose |
| --- | --- |
| `AndroidManifest.xml` patched in binary AXML | Adds unexported `<provider android:name="dev.surfloader.bootstrap.BootstrapProvider" android:authorities="<newPackage>.bootstrap" .../>` as the **first child** of `<application>`, sets `android:extractNativeLibs="true"`, and by default renames the package to `<stock>.surfloader`. Declared permissions, old-package-prefixed identifiers, and provider authorities are rewritten/namespaced so the patched app can coexist with the stock app; empty `taskAffinity` and colon-prefixed private names are preserved. |
| `resources.arsc` package name | Renamed to match the companion manifest package (fixed 128-char UTF-16LE field, stored uncompressed and 4-byte aligned) so Unity/SDK `getIdentifier(..., getPackageName())` lookups still resolve. Otherwise Unity crashes during player startup with `Resources$NotFoundException`. |
| Packaged asset identifiers | `assets/environments/environment_build.json` (`androidApplicationIdentifier`) and `assets/google-services-desktop.json` (`package_name`) are kept in sync with the companion package. |
| Next free `classesN.dex` | Contains only `BootstrapProvider` (DEX 037 for minSdk 24). `onCreate` lazily loads `libsurfloader.so` inside `try/catch(Throwable)` and calls native `start(Context)`; a load/start failure logs and lets the game continue. |
| `lib/arm64-v8a/libsurfloader.so` | Loader + vendored Dobby hooking engine (16 KB LOAD-aligned, built for API 24). |
| `lib/arm64-v8a/libslmod_*.so` | Embedded mods, extracted by Android into the app's read-only `nativeLibraryDir` (executable). None are embedded by default. |
| Old `META-INF/*.SF/.RSA/.DSA/.EC/MANIFEST.MF` | Removed before re-signing. |

At process start Android constructs the bootstrap provider before the game's
launcher activity. The provider starts the loader's detached thread, which
waits for `libunity.so` and `libil2cpp.so` (configurable), then `dlopen`s
embedded mods from `nativeLibraryDir` (and optionally external mods from
`<data>/surfloader/mods/`). Mods export one C symbol, `sl_mod_entry`, and
receive a versioned host API (logging, module lookup, symbol lookup, pattern
scanning, memory patching, inline hooks). See
[docs/MODDING.md](docs/MODDING.md). The example `libslmod_demo.so` is not
shipped by default: its experimental `eglSwapBuffers` hook is compiled out
unless built with `SURFLOADER_DEMO_HOOK_EGL=ON`.

### In-game Mods button

While the home screen is shown, a **MODS** button is cloned at runtime from
one of the game's own bottom-bar `SimpleButton`s (the Missions button) and
relabelled, so it uses the game's real artwork, font, and press animation. It
is compiled by the native loader's IL2CPP bridge (`native/src/unity_ui.cpp`):
the main-menu slice lifecycle is hooked, the clone is parented above the
bottom bar at the top-right, and its click handler is replaced so it opens
the mods panel instead of the Missions screen. Because the clone is attached
to the home-screen slice hierarchy, it appears only on the home screen, is
fixed in place (not draggable), and disappears during gameplay and other
screens; no game code or assets are shipped in SurfLoader.

Tapping it opens a dark, game-styled dialog listing every mod SurfLoader
loaded for this process (name, version, author, and whether `init` succeeded).
The dialog is implemented by the bootstrap DEX
(`dev.surfloader.bootstrap.ModsOverlay`) and driven through JNI from the
native bridge; all UI work is marshalled to the Android main thread and every
failure is caught and logged so it can never crash the game.

Logs go to logcat tag `SurfLoader` and `<data>/surfloader/loader.log`.

## Building

Requirements (tested in this environment):

- Android SDK with build-tools (36.1.0), platform 36, and NDK r27
  (`27.3.13750724`)
- CMake 3.22+ and Ninja (Android SDK CMake 3.31.6 works)
- JDK 17+ (Java 21 tested) and Python 3.8+

```bash
# Rebuild everything in order (native -> bootstrap -> manager)
./scripts/build_all.sh

# Or individually:
# 1. Build libsurfloader.so and libslmod_demo.so -> dist/arm64-v8a/
./scripts/build_native.sh

# 2. Build dist/bootstrap.dex (javac + d8)
./scripts/build_bootstrap.sh

# 3. Build the manager APK -> dist/surfloader-manager.apk (debug-signed)
./scripts/build_manager.sh
```

Environment overrides: `ANDROID_HOME` (default `/config/android-sdk`),
`ANDROID_NDK_HOME`, `CMAKE_BIN`, `NINJA_BIN`, `ANDROID_*` knobs in
`build_bootstrap.sh` (`BUILD_TOOLS_VERSION`, `API_LEVEL`).

## Using the manager (on-device)

Install `dist/surfloader-manager.apk`, allow "Install unknown apps" for
SurfLoader Manager when prompted, then open the app:

1. **Home** mirrors Revenge Manager's Home layout: app icon, current/latest
   version, the one-tap Install / Update button, Launch / Info / Uninstall
   actions, and the scrollable commit feed for this repository.
2. **Install / Update** opens the installer step screen
   (Download → Patching → Installing) and runs resolve → download/cache →
   stage loader/bootstrap/mods → patch manifest/repack → sign → verify →
   install. If Android has not granted "Install unknown apps" to SurfLoader
   Manager yet, the installer opens the system settings screen, waits for you
   to enable it, and then continues the install automatically. Retry/cancel/log
   export are available from the same screen.
3. **Import stock APK** (Settings → Stock APK & Mods) accepts a universal or arm64-v8a
   stock Subway Surfers APK for offline use; **Clear cache** drops the cached
   stock APK.
4. **Mods** (Settings → Stock APK & Mods) shows bundled/imported mods and lets you
   import extra arm64 `.so` mods, stored under `<files>/mods/` and packaged as
   `lib/arm64-v8a/libslmod_<name>.so`. No mods are bundled by default; the
   example `libslmod_demo.so` can be imported explicitly for testing. Imported
   names that conflict with a bundled mod are rejected at patch time.
5. **Settings** covers Stock APK & Mods imports, appearance/theme, update-check interval, install method
   (PackageManager or Shizuku), log options, and (after 10 taps on About's
   version) developer options such as the patched package name and downgrade
   toggle.

The patched app is installed as `com.kiloo.subwaysurf.surfloader`, next to
the untouched stock game. Launch it from Home. On a new game release, tap
Install / Update again: the same package ID and persistent signing key are
reused, so Android updates the existing patched app in place. The WorkManager
update checker compares APKPure's latest stock version against the installed
patched app and posts a notification on newer releases (interval configurable
in Settings → Advanced).

Files kept by the manager (private app storage):

- `<files>/stock/stock.apk` — cached, validated stock APK
- `<files>/mods/*.so` — imported mods to embed
- `<files>/signing/signing.p12`, `signing.pass` — persistent RSA-2048 signing key
- `<cache>/installer/…` — per-run staging and the unified patched APK
  (wiped on every run / clear cache)

Back up `signing.p12` and `signing.pass` if you want to keep being able to
update an installed patched app after reinstalling/clearing the manager.

The fork retains Revenge Manager's OSL-3.0 license (`manager/LICENSE`) and
credits in the About screen. The source of this fork is provided under the same
license.

> The prebuilt manager APK is debug-signed with Gradle's debug key. For sharing
> or long-term use, configure your own release signing config.

## Desktop patcher

The Python patcher performs the same injection off-device and signs with a
JKS/PKCS12 keystore via `zipalign` and `apksigner` from Android build-tools:

```bash
python3 patcher/surfpatcher.py patch \
  --input stock.apk \
  --output patched.apk \
  --keystore keys/surfloader.jks \
  --generate-keystore            # first run only; uses keytool

# Useful options:
#   --package com.example.custom  explicit companion package
#   --keep-package                keep stock package ID (usually fails to install
#                                 because stock signature differs)
#   --no-mods | --mod path/to/libfoo.so
#   --unsigned                    zipalign only, skip signing
#   --ks-pass / --key-alias / --key-pass (defaults: surfloader / surfloader / surfloader)

python3 patcher/surfpatcher.py inspect patched.apk
```

Default mods come from `dist/bundled-mods/arm64-v8a/libslmod_*.so` (none are
present by default; pass `--mod dist/arm64-v8a/libslmod_demo.so` to embed the
example). The output `lib/arm64-v8a/libsurfloader.so` and `libslmod_*.so`
entries are stored uncompressed and aligned to 16 KB (`zipalign -P 16 4`);
`resources.arsc` is stored uncompressed and its package name is renamed to the
patched package; Unity environment and Google-services package identifiers in
packaged assets are updated as well (leaving Amazon/iOS identifiers untouched).

## Tests

```bash
# Python: AXML round-trip, manifest rename/keep modes, zip repack, zipalign, signing
python3 -m unittest discover -s tests -v

# Java/Kotlin patcher (JVM unit tests, no device needed)
cd manager && ANDROID_HOME=/config/android-sdk ./gradlew :app:testDebugUnitTest
```

Python fixture bytes come from the existing `GamePresence-release.apk` manifest
and resource table (`tests/fixtures/`), so tests exercise real aapt2-compiled
AXML rather than only our own writer. `zipalign`, `aapt2`, `keytool`, and
`apksigner` checks run when those tools are available and are skipped otherwise.

## Updating the loader in the manager

A Gradle `syncLoaderAssets` task stages only `dist/bootstrap.dex` and
`dist/arm64-v8a/libsurfloader.so` (plus any
`dist/bundled-mods/arm64-v8a/libslmod_*.so`) into the manager's assets, so
`dist/arm64-v8a/libslmod_demo.so` and `dist/surfloader-manager.apk` are never
embedded into the manager by accident. After rebuilding the loader binaries or
`dist/bootstrap.dex`, rerun `./scripts/build_manager.sh` and reinstall the
manager. Rebuild the patched game APK from the cached stock APK so the new
loader binaries are injected.

## Limitations and caveats

- **Not yet validated on the live game/device.** The synthetic end-to-end flow,
  AXML/manifest rewrite, zip alignment, signatures, and patching of a real
  Subway Surfers 3.73.1 APK are verified; actual Unity/IL2CPP startup timing,
  16 KB page devices, PackageInstaller/Shizuku behavior on OEM ROMs, and
  on-device runtime of the pure-Java patcher/signing stack still need physical
  arm64 device testing.
- **Stock APK source.** Updates are resolved from APKPure's app metadata API
  first, then its public download endpoint; either may change, rate-limit, or
  serve a different version than expected. The manager validates the
  downloaded APK and compares manifest versions; manual stock APK import is
  the fallback.
- **Fork provenance.** `manager/` is a modified fork of Revenge Manager;
  Discord/LSPatch integrations were removed and the installer/preferences were
  retargeted. Revenge Manager's OSL-3.0 license and attribution must be kept
  when redistributing.
- **Target is arm64-v8a only.** The loader and mods reject other ABIs.
- **Package rename is best-effort.** Rewriting package-scoped manifest names
  (relative components, authorities, declared permissions and references,
  task affinity, process names, `<queries><package>`, instrumentation target),
  the `resources.arsc` package name, and packaged environment/Google-services
  identifiers covers the standard Unity launch path. Game-specific hardcoded
  assumptions (for example `BuildDetails` integrity reports or store links
  embedded in `global-metadata.dat`) may still notice the different package
  name. Use `--keep-package` on the desktop patcher if you have a
  matching-signature setup; side-by-side companion mode otherwise.
- **External mods under `<data>/surfloader/mods/` are best-effort.** Android
  10+ SELinux/W^X restrictions can block `dlopen` from app data; embedded mods
  in `lib/arm64-v8a/` are the reliable path and are what the manager uses.
- **Signing key security.** The generated key and password live in the
  manager's private app data. Anyone with that key (or root access to the
  device) can sign updates accepted by the patched app.
- **Game updates.** A game update that changes native layout, adds
  anti-tamper/integrity checks, or changes Unity internals may require loader
  and mod updates. Signature checks or SafetyNet/Play Integrity-style checks
  may fail for a modified APK.
- **Legal/ToS.** Use only with APKs you legally own, for personal use. Modifying
  Subway Surfers may violate its terms of service and can result in account
  bans. Do not redistribute patched APKs, stock game code, or assets. This
  project ships no game code and no bypasses for server-side or purchase
  checks.

#!/usr/bin/env bash
# Builds libsurfloader.so and the example demo mod for arm64-v8a, strips
# them, and copies the release binaries into dist/arm64-v8a/. The example demo
# mod is not bundled into patched APKs unless explicitly requested/imported.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/config/android-sdk}}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" ]]; then
    for candidate in "$SDK"/ndk/*; do
        if [[ -d "$candidate" ]]; then
            NDK="$candidate"
        fi
    done
fi
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
    echo "error: Android NDK not found; set ANDROID_NDK_HOME" >&2
    exit 1
fi

CMAKE_BIN="${CMAKE_BIN:-}"
if [[ -z "$CMAKE_BIN" ]]; then
    for candidate in "$SDK"/cmake/*/bin/cmake; do
        if [[ -x "$candidate" ]]; then
            CMAKE_BIN="$candidate"
        fi
    done
fi
if [[ -z "$CMAKE_BIN" ]]; then
    CMAKE_BIN="$(command -v cmake || true)"
fi
if [[ -z "$CMAKE_BIN" || ! -x "$CMAKE_BIN" ]]; then
    echo "error: cmake not found (looked in \$ANDROID_HOME/cmake and PATH)" >&2
    exit 1
fi

NINJA_BIN="${NINJA_BIN:-}"
if [[ -z "$NINJA_BIN" ]]; then
    for candidate in "$SDK"/cmake/*/bin/ninja; do
        if [[ -x "$candidate" ]]; then
            NINJA_BIN="$candidate"
        fi
    done
fi
if [[ -z "$NINJA_BIN" ]]; then
    NINJA_BIN="$(command -v ninja || true)"
fi

STRIP="${STRIP:-$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip}"
if [[ ! -x "$STRIP" ]]; then
    echo "error: llvm-strip not found at $STRIP" >&2
    exit 1
fi

BUILD_DIR="$ROOT/native/build"
OUT_DIR="$BUILD_DIR/out"
DIST_ABI="$ROOT/dist/arm64-v8a"
mkdir -p "$OUT_DIR" "$DIST_ABI"

GENERATOR_ARGS=()
if [[ -n "$NINJA_BIN" && -x "$NINJA_BIN" ]]; then
    GENERATOR_ARGS=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$NINJA_BIN")
fi

"$CMAKE_BIN" \
    -S "$ROOT/native" \
    -B "$BUILD_DIR" \
    "${GENERATOR_ARGS[@]}" \
    "-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-24 \
    -DCMAKE_BUILD_TYPE=Release \
    "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=$OUT_DIR"

"$CMAKE_BIN" --build "$BUILD_DIR" --target surfloader slmod_demo

for lib in libsurfloader.so libslmod_demo.so; do
    if [[ ! -f "$OUT_DIR/$lib" ]]; then
        echo "error: build did not produce $OUT_DIR/$lib" >&2
        exit 1
    fi
    cp "$OUT_DIR/$lib" "$DIST_ABI/$lib"
    "$STRIP" --strip-unneeded "$DIST_ABI/$lib"
done

# Fail early if the linker did not honor the 16 KB LOAD alignment.
for lib in libsurfloader.so libslmod_demo.so; do
    READELF="${READELF:-$(dirname "$STRIP")/llvm-readelf}"
    if [[ -x "$READELF" ]]; then
        align="$("$READELF" -lW "$DIST_ABI/$lib" | awk '/LOAD/{print $NF; exit}')"
        if [[ "$align" != "0x4000" && "$align" != "0x10000" ]]; then
            echo "error: $lib LOAD alignment is $align (expected >= 0x4000 for 16 KB pages)" >&2
            exit 1
        fi
    fi
done

ls -la "$DIST_ABI"

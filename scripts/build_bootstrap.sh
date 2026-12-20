#!/usr/bin/env bash
# Compiles BootstrapProvider.java into dist/bootstrap.dex using javac + d8.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-/config/android-sdk}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-36.0.0}"
API_LEVEL="${API_LEVEL:-36}"

BUILD_TOOLS="$SDK/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK/platforms/android-$API_LEVEL/android.jar"
D8="$BUILD_TOOLS/d8"
if [[ ! -x "$D8" ]]; then
    D8="$(command -v d8 || true)"
fi
if [[ -z "$D8" || ! -x "$D8" ]]; then
    echo "error: d8 not found (looked in $BUILD_TOOLS and PATH)" >&2
    exit 1
fi
if [[ ! -f "$ANDROID_JAR" ]]; then
    echo "error: android.jar not found at $ANDROID_JAR" >&2
    exit 1
fi

OUT="$ROOT/build/bootstrap"
DIST="$ROOT/dist"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$DIST"

mapfile -t SOURCES < <(find "$ROOT/bootstrap/java" -name '*.java' | sort)
if [[ ${#SOURCES[@]} -eq 0 ]]; then
    echo "error: no bootstrap Java sources found" >&2
    exit 1
fi

javac \
    -encoding UTF-8 \
    -source 8 -target 8 \
    -Xlint:-options \
    -classpath "$ANDROID_JAR" \
    -d "$OUT/classes" \
    "${SOURCES[@]}"

mapfile -t CLASSES < <(find "$OUT/classes" -name '*.class' | sort)
# minSdk 24 matches the stock game; d8 emits a DEX version compatible with it.
"$D8" \
    --release \
    --min-api 24 \
    --lib "$ANDROID_JAR" \
    --output "$OUT/dex" \
    "${CLASSES[@]}"

cp "$OUT/dex/classes.dex" "$DIST/bootstrap.dex"
echo "built $DIST/bootstrap.dex ($(stat -c %s "$DIST/bootstrap.dex") bytes)"

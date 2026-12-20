#!/usr/bin/env bash
# Builds the SurfLoader manager APK (debug-signed for sideloading) and
# copies it to dist/surfloader-manager.apk.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/config/android-sdk}}"
export ANDROID_HOME="$SDK"

cd "$ROOT/manager"
./gradlew :app:assembleDebug --console=plain

APK="$ROOT/manager/app/build/outputs/apk/debug/surfloader-manager.apk"
if [[ ! -f "$APK" ]]; then
    echo "error: manager APK not produced at $APK" >&2
    exit 1
fi
mkdir -p "$ROOT/dist"
cp "$APK" "$ROOT/dist/surfloader-manager.apk"
ls -la "$ROOT/dist/surfloader-manager.apk"

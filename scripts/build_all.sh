#!/usr/bin/env bash
# Rebuilds all SurfLoader artifacts in dependency order.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

"$ROOT/scripts/build_native.sh"
"$ROOT/scripts/build_bootstrap.sh"
"$ROOT/scripts/build_manager.sh"

echo "All artifacts are in $ROOT/dist:"
ls -la "$ROOT/dist" "$ROOT/dist/arm64-v8a"

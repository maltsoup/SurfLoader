"""Shared helpers for the SurfLoader patcher tests."""

from __future__ import annotations

import sys
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent
PATCHER_DIR = PROJECT_ROOT / "patcher"
FIXTURES_DIR = PROJECT_ROOT / "tests" / "fixtures"
DIST_DIR = PROJECT_ROOT / "dist"

if str(PATCHER_DIR) not in sys.path:
    sys.path.insert(0, str(PATCHER_DIR))


def fixture_manifest_bytes() -> bytes:
    return (FIXTURES_DIR / "gamepresence-manifest.bin").read_bytes()

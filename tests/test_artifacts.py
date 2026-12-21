"""Sanity checks for the staged bootstrap DEX and native loader artifacts."""

from __future__ import annotations

import struct
import unittest
from pathlib import Path

from _util import DIST_DIR


class ArtifactTest(unittest.TestCase):
    def test_bootstrap_dex_contains_overlay_classes(self):
        dex = (DIST_DIR / "bootstrap.dex").read_bytes()
        self.assertEqual(dex[:8], b"dex\n037\x00")
        # DEX header file_size is little-endian at offset 32 and must match.
        self.assertEqual(struct.unpack_from("<I", dex, 32)[0], len(dex))
        for marker in (
            b"Ldev/surfloader/bootstrap/BootstrapProvider;",
            b"Ldev/surfloader/bootstrap/ModsOverlay;",
            b"nativeListMods",
            b"showPanel",
            b"SurfLoader",
        ):
            self.assertIn(marker, dex)

    def test_loader_exports_jni_entry_points(self):
        so = (DIST_DIR / "arm64-v8a" / "libsurfloader.so").read_bytes()
        self.assertEqual(so[:4], b"\x7fELF")
        for symbol in (
            b"JNI_OnLoad",
            b"Java_dev_surfloader_bootstrap_BootstrapProvider_start",
            b"Java_dev_surfloader_bootstrap_ModsOverlay_nativeListMods",
        ):
            self.assertIn(symbol, so)
        for marker in (
            b"MainMenuSlice",
            b"SimpleButton",
            b"ViewFullyShown",
            b"SurfLoaderModsButton",
        ):
            self.assertIn(marker, so)

    def test_slice_hooks_use_per_target_trampolines(self):
        source = (
            DIST_DIR.parent / "native" / "src" / "unity_ui.cpp"
        ).read_text(encoding="utf-8")
        self.assertIn("g_view_originals[kMaxSliceHooks]", source)
        self.assertIn("g_destroy_originals[kMaxSliceHooks]", source)
        self.assertNotIn("g_original_view_fully_shown", source)
        self.assertNotIn("g_original_destroy", source)

    def test_loader_thread_never_attaches_to_il2cpp(self):
        # The loader thread only resolves metadata; attaching it to IL2CPP
        # while il2cpp_init() is still running on the game's main thread
        # crashed the game on launch. Managed calls happen on the game's own
        # main thread from the ViewFullyShown hook instead.
        source = (
            DIST_DIR.parent / "native" / "src" / "unity_ui.cpp"
        ).read_text(encoding="utf-8")
        self.assertNotIn("il2cpp_thread_attach", source)
        self.assertNotIn("il2cpp_thread_detach", source)
        self.assertIn("gchandle_new", source)
        self.assertIn("gchandle_get_target", source)
        # Hook wrappers must forward the real (self, MethodInfo*) ABI.
        self.assertIn("void on_view_fully_shown_hook(void* self, const void* method_info)", source)
        self.assertIn("void on_button_clicked(void* self, const void* method_info)", source)


if __name__ == "__main__":
    unittest.main()

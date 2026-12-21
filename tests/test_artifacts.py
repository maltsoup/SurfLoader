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

    def test_runtime_invoke_arguments_are_pointers_to_storage(self):
        # il2cpp_runtime_invoke expects an array of pointers to argument
        # storage; the generated invoker dereferences each slot. Passing a
        # reference argument (object/string) directly crashed in the invoker.
        source = (
            DIST_DIR.parent / "native" / "src" / "unity_ui.cpp"
        ).read_text(encoding="utf-8")
        for snippet in (
            "void* params[2] = {&type_arg, &include_inactive};",
            "void* instantiate_params[1] = {&source_arg};",
            "void* params[1] = {&object_arg};",
            "void* parent_params[2] = {&container_arg, &world_position_stays};",
            "void* label_params[1] = {&label_arg};",
            "void* name_params[1] = {&name_arg};",
        ):
            self.assertIn(snippet, source)
        for broken in (
            "void* params[2] = {type_object, &include_inactive};",
            "void* instantiate_params[1] = {source};",
            "void* params[1] = {object};",
            "void* parent_params[2] = {container, &world_position_stays};",
            "void* label_params[1] = {label};",
            "void* name_params[1] = {name};",
        ):
            self.assertNotIn(broken, source)

    def test_dobby_patch_checks_mprotect_and_build_errors(self):
        root = DIST_DIR.parent
        code_patch = (
            root / "third_party" / "dobby" / "source" / "Backend" / "UserMode"
            / "ExecMemory" / "code-patch-tool-posix.cc"
        ).read_text(encoding="utf-8")
        self.assertIn("if (mprotect((void *)patch_page, patch_length, PROT_READ | PROT_WRITE | PROT_EXEC) != 0)", code_patch)
        self.assertIn("size_t patch_length = (size_t)(patch_end_page - patch_page) + (size_t)page_size;", code_patch)
        routing = (
            root / "third_party" / "dobby" / "source" / "InterceptRouting" / "InlineHookRouting.h"
        ).read_text(encoding="utf-8")
        build_check = routing.index("if (routing->error) {")
        active_call = routing.index("routing->Active();")
        self.assertLess(build_check, active_call)


if __name__ == "__main__":
    unittest.main()

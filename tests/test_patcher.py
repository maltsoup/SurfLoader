"""End-to-end tests for the desktop patcher (zip repack, zipalign, signing)."""

from __future__ import annotations

import io
import json
import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from _util import DIST_DIR, FIXTURES_DIR, PROJECT_ROOT, fixture_manifest_bytes

import surfpatcher as sp
from axml import parse_axml


def make_stock_apk(path: Path, *, manifest: bytes | None = None, dex: bool = True,
                   arm64: bool = True, extra_entries=()) -> Path:
    with zipfile.ZipFile(path, "w") as zf:
        if manifest is not False:
            zf.writestr("AndroidManifest.xml", fixture_manifest_bytes() if manifest is None else manifest)
        if dex:
            zf.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * 108)
        if arm64:
            info = zipfile.ZipInfo("lib/arm64-v8a/libdummy.so")
            info.compress_type = zipfile.ZIP_DEFLATED
            zf.writestr(info, b"\x7fELF" + b"\x00" * 64)
            info = zipfile.ZipInfo("lib/armeabi-v7a/libdummy.so")
            info.compress_type = zipfile.ZIP_DEFLATED
            zf.writestr(info, b"\x7fELF" + b"\x00" * 64)
        # resources.arsc must end up stored/uncompressed in the patched APK;
        # a real aapt2-compiled table keeps `aapt2 dump xmltree` happy.
        info = zipfile.ZipInfo("resources.arsc")
        info.compress_type = zipfile.ZIP_DEFLATED
        zf.writestr(info, (FIXTURES_DIR / "gamepresence-resources.arsc").read_bytes())
        # Stale signature files must be dropped.
        zf.writestr("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n")
        zf.writestr("META-INF/CERT.SF", b"Signature-Version: 1.0\n")
        zf.writestr("META-INF/CERT.RSA", b"not really a signature")
        zf.writestr("META-INF/com/android/build/gradle/app-metadata.properties", b"appMetadataVersion=1.1\n")
        zf.writestr("res/layout/main.xml", b"<layout/>")
        for name, data in extra_entries:
            zf.writestr(name, data)
    return path


class PatcherTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="slpatcher-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.loader = DIST_DIR / "arm64-v8a" / "libsurfloader.so"
        self.demo_mod = DIST_DIR / "arm64-v8a" / "libslmod_demo.so"
        self.bootstrap = DIST_DIR / "bootstrap.dex"
        self.assertTrue(self.loader.is_file(), "run scripts/build_native.sh first")
        self.assertTrue(self.demo_mod.is_file(), "run scripts/build_native.sh first")
        self.assertTrue(self.bootstrap.is_file(), "run scripts/build_bootstrap.sh first")

    def _patch(self, stock: Path, out: Path, **kwargs):
        kwargs.setdefault("loader", self.loader)
        kwargs.setdefault("bootstrap", self.bootstrap)
        kwargs.setdefault("mods", [self.demo_mod])
        return sp.build_patched_apk(stock, out, **kwargs)

    def test_unsigned_patch_and_manifest(self):
        stock = make_stock_apk(self.tmp / "stock.apk", extra_entries=[
            ("classes2.dex", b"dex\n035\x00" + b"\x11" * 100),
            ("classes4.dex", b"dex\n035\x00" + b"\x22" * 100),
        ])
        out = self.tmp / "patched.apk"
        result = self._patch(stock, out)

        # Next free dex index (classes3.dex) is reused for the bootstrap dex.
        self.assertEqual(result.dex_entry, "classes3.dex")
        self.assertEqual(result.stock_package, "com.gamepresence")
        self.assertEqual(result.package_name, "com.gamepresence.surfloader")
        self.assertTrue(result.manifest_report.package_renamed)
        self.assertTrue(result.manifest_report.provider_added)
        self.assertEqual(result.embedded_mods, ["libslmod_demo.so"])
        self.assertFalse(result.signed)
        self.assertEqual(result.sha256, sp.sha256_of(out))

        # Reparsed manifest has the companion package, bootstrap provider,
        # extractNativeLibs=true and untouched absolute component names.
        zf = zipfile.ZipFile(out)
        self.addCleanup(zf.close)
        doc = parse_axml(zf.read("AndroidManifest.xml"))
        self.assertEqual(doc.root.get_string("package", namespace=""), "com.gamepresence.surfloader")
        app = doc.root.first("application")
        self.assertEqual(app.get_string("extractNativeLibs"), "true")
        self.assertEqual(app.children[0].name, "provider")
        self.assertEqual(app.children[0].get_string("name"), sp.BOOTSTRAP_CLASS)
        self.assertEqual(app.children[0].get_string("authorities"),
                         "com.gamepresence.surfloader.bootstrap")
        self.assertEqual(app.children[0].get_string("exported"), "false")
        self.assertEqual(app.get_string("name"), "com.gamepresence.App")
        self.assertEqual(app.find_all("activity")[0].get_string("name"), "com.gamepresence.MainActivity")

        # Added / injected entries.
        self.assertEqual(zf.read("classes3.dex"), self.bootstrap.read_bytes())
        self.assertEqual(zf.read("lib/arm64-v8a/libsurfloader.so"), self.loader.read_bytes())
        self.assertEqual(zf.read("lib/arm64-v8a/libslmod_demo.so"), self.demo_mod.read_bytes())
        info = zf.getinfo("lib/arm64-v8a/libsurfloader.so")
        self.assertEqual(info.compress_type, zipfile.ZIP_STORED)
        self.assertEqual(zf.getinfo("lib/arm64-v8a/libslmod_demo.so").compress_type, zipfile.ZIP_STORED)
        self.assertEqual(zf.getinfo("resources.arsc").compress_type, zipfile.ZIP_STORED)

        # resources.arsc must carry the renamed package or Unity's
        # getIdentifier(..., getPackageName()) lookups return 0 and crash.
        arsc = zf.read("resources.arsc")
        self.assertEqual(sp.read_resources_package_name(arsc), "com.gamepresence.surfloader")

        # Original unrelated entries survive; stale signatures are removed.
        names = set(zf.namelist())
        self.assertIn("classes.dex", names)
        self.assertIn("classes2.dex", names)
        self.assertIn("classes4.dex", names)
        self.assertIn("res/layout/main.xml", names)
        self.assertIn("lib/arm64-v8a/libdummy.so", names)
        self.assertNotIn("lib/armeabi-v7a/libdummy.so", names)
        self.assertIn("META-INF/com/android/build/gradle/app-metadata.properties", names)
        self.assertNotIn("META-INF/MANIFEST.MF", names)
        self.assertNotIn("META-INF/CERT.SF", names)
        self.assertNotIn("META-INF/CERT.RSA", names)
        zf.close()

        # zipalign must accept the output with 16 KB page alignment support.
        zipalign = sp.find_android_build_tool("zipalign")
        if zipalign:
            proc = subprocess.run([zipalign, "-c", "-P", "16", "4", str(out)], capture_output=True, text=True)
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

        # AXML must also be accepted by aapt2's real parser.
        aapt2 = sp.find_android_build_tool("aapt2")
        if aapt2:
            proc = subprocess.run(
                [aapt2, "dump", "xmltree", "--file", "AndroidManifest.xml", str(out)],
                capture_output=True, text=True,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertIn("com.gamepresence.surfloader", proc.stdout)
            self.assertIn("dev.surfloader.bootstrap.BootstrapProvider", proc.stdout)
            self.assertIn("extractNativeLibs", proc.stdout)

    def test_keep_package_and_explicit_package(self):
        stock = make_stock_apk(self.tmp / "stock.apk")
        out = self.tmp / "kept.apk"
        result = self._patch(stock, out, keep_package=True)
        self.assertEqual(result.package_name, "com.gamepresence")
        self.assertFalse(result.manifest_report.package_renamed)
        doc = parse_axml(zipfile.ZipFile(out).read("AndroidManifest.xml"))
        self.assertEqual(doc.root.get_string("package", namespace=""), "com.gamepresence")
        self.assertEqual(doc.root.first("application").children[0].get_string("authorities"),
                         "com.gamepresence.bootstrap")

        out2 = self.tmp / "explicit.apk"
        result2 = self._patch(stock, out2, new_package="com.example.custom")
        self.assertEqual(result2.package_name, "com.example.custom")
        doc2 = parse_axml(zipfile.ZipFile(out2).read("AndroidManifest.xml"))
        self.assertEqual(doc2.root.first("application").children[0].get_string("authorities"),
                         "com.example.custom.bootstrap")

        with zipfile.ZipFile(out) as zf:
            self.assertEqual(sp.read_resources_package_name(zf.read("resources.arsc")), "com.gamepresence")
        with zipfile.ZipFile(out2) as zf:
            self.assertEqual(sp.read_resources_package_name(zf.read("resources.arsc")), "com.example.custom")

    def test_packages_asset_identifiers_and_resources_arsc(self):
        env_build = json.dumps({
            "id": "store",
            "amazonApplicationIdentifier": "com.gamepresence",
            "androidApplicationIdentifier": "com.gamepresence",
            "iosApplicationIdentifier": "com.gamepresence.ios",
        }).encode("utf-8")
        google_services = (
            '{\r\n  "client": [{\r\n    "client_info": {\r\n'
            '      "android_client_info": {\r\n'
            '        "package_name": "com.gamepresence"\r\n'
            '      }\r\n    }\r\n  }]\r\n}'
        ).encode("utf-8")
        stock = make_stock_apk(self.tmp / "stock.apk", extra_entries=[
            (sp.ENVIRONMENT_BUILD_ENTRY, env_build),
            (sp.GOOGLE_SERVICES_DESKTOP_ENTRY, google_services),
        ])
        out = self.tmp / "patched.apk"
        self._patch(stock, out, mods=[])

        with zipfile.ZipFile(out) as zf:
            parsed_env = json.loads(zf.read(sp.ENVIRONMENT_BUILD_ENTRY))
            self.assertEqual(parsed_env["androidApplicationIdentifier"],
                             "com.gamepresence.surfloader")
            self.assertEqual(parsed_env["amazonApplicationIdentifier"], "com.gamepresence")
            self.assertEqual(parsed_env["iosApplicationIdentifier"], "com.gamepresence.ios")
            parsed_google = json.loads(zf.read(sp.GOOGLE_SERVICES_DESKTOP_ENTRY))
            self.assertEqual(parsed_google["client"][0]["client_info"]["android_client_info"]["package_name"],
                             "com.gamepresence.surfloader")
            self.assertEqual(sp.read_resources_package_name(zf.read("resources.arsc")),
                             "com.gamepresence.surfloader")
        # assets stay stored/uncompressed like the stock Unity assets
        with zipfile.ZipFile(out) as zf:
            self.assertEqual(zf.getinfo(sp.ENVIRONMENT_BUILD_ENTRY).compress_type, zipfile.ZIP_STORED)

    def test_resources_arsc_validation(self):
        fixture = (FIXTURES_DIR / "gamepresence-resources.arsc").read_bytes()
        self.assertEqual(sp.read_resources_package_name(fixture), "com.gamepresence")
        patched = sp.patch_resources_arsc(fixture, "com.gamepresence", "com.example.newpkg")
        self.assertEqual(sp.read_resources_package_name(patched), "com.example.newpkg")
        self.assertEqual(len(patched), len(fixture))
        self.assertEqual(sp.patch_resources_arsc(fixture, "com.gamepresence", "com.gamepresence"), fixture)
        with self.assertRaises(sp.PatchError):
            sp.patch_resources_arsc(fixture, "com.nonexistent", "com.example.newpkg")
        with self.assertRaises(sp.PatchError):
            sp.patch_resources_arsc(fixture, "com.gamepresence", "x" * 128)
        with self.assertRaises(sp.PatchError):
            sp.patch_resources_arsc(b"short", "com.gamepresence", "com.example.newpkg")

        # A stock APK without resources.arsc must be rejected.
        stock = make_stock_apk(self.tmp / "stock.apk")
        rebuilt = self.tmp / "noarsc.apk"
        with zipfile.ZipFile(stock) as zin, zipfile.ZipFile(rebuilt, "w") as zout:
            for info in zin.infolist():
                if info.filename != "resources.arsc":
                    zout.writestr(info, zin.read(info))
        with self.assertRaises(sp.PatchError):
            self._patch(rebuilt, self.tmp / "out.apk", mods=[])

    def test_default_mods_and_no_mods(self):
        stock = make_stock_apk(self.tmp / "stock.apk")
        # No mods are bundled by default: the demo mod in dist/arm64-v8a is an
        # explicit/import-only example and must not be injected into the game
        # unless the user requests it.
        result = sp.build_patched_apk(stock, self.tmp / "default.apk",
                                      loader=self.loader, bootstrap=self.bootstrap)
        self.assertEqual(result.embedded_mods, [])
        default_names = zipfile.ZipFile(result.output).namelist()
        self.assertIn("lib/arm64-v8a/libsurfloader.so", default_names)
        self.assertFalse(any(n.startswith("lib/arm64-v8a/libslmod_") for n in default_names))

        result_demo = sp.build_patched_apk(stock, self.tmp / "demo.apk",
                                           loader=self.loader, bootstrap=self.bootstrap,
                                           mods=[self.demo_mod])
        self.assertEqual(result_demo.embedded_mods, ["libslmod_demo.so"])

        result2 = sp.build_patched_apk(stock, self.tmp / "nomods.apk",
                                       loader=self.loader, bootstrap=self.bootstrap, mods=[])
        self.assertEqual(result2.embedded_mods, [])
        names = zipfile.ZipFile(result2.output).namelist()
        self.assertIn("lib/arm64-v8a/libsurfloader.so", names)
        self.assertFalse(any(n.startswith("lib/arm64-v8a/libslmod_") for n in names))

    def test_mod_entry_naming_and_duplicates(self):
        self.assertEqual(sp._embedded_lib_entry_name("libfoo.so"), "lib/arm64-v8a/libslmod_foo.so")
        self.assertEqual(sp._embedded_lib_entry_name("foo.so"), "lib/arm64-v8a/libslmod_foo.so")
        self.assertEqual(sp._embedded_lib_entry_name("libslmod_bar.so"), "lib/arm64-v8a/libslmod_bar.so")
        with self.assertRaises(sp.PatchError):
            sp._embedded_lib_entry_name("foo.txt")
        with self.assertRaises(sp.PatchError):
            sp._embedded_lib_entry_name("lib.so")

        stock = make_stock_apk(self.tmp / "stock.apk")
        dup_a = self.tmp / "libdup.so"
        dup_b = self.tmp / "dup.so"
        shutil.copyfile(self.demo_mod, dup_a)
        shutil.copyfile(self.demo_mod, dup_b)
        with self.assertRaises(sp.PatchError) as ctx:
            self._patch(stock, self.tmp / "dup.apk", mods=[dup_a, dup_b])
        self.assertIn("duplicate embedded mod", str(ctx.exception))

    def test_rejects_bad_inputs(self):
        out = self.tmp / "out.apk"

        with self.assertRaises(sp.PatchError):
            self._patch(self.tmp / "missing.apk", out)

        with self.assertRaises(sp.PatchError):
            self._patch(make_stock_apk(self.tmp / "nodex.apk", dex=False), out)

        with self.assertRaises(sp.PatchError):
            self._patch(make_stock_apk(self.tmp / "noarm.apk", arm64=False), out)

        nomani = make_stock_apk(self.tmp / "nomani.apk", manifest=False)
        with self.assertRaises(sp.PatchError):
            self._patch(nomani, out)

        # Non-arm64 mod must be rejected (fake x86_64 ELF).
        bad_mod = self.tmp / "bad.so"
        elf = bytearray(64)
        elf[0:4] = b"\x7fELF"
        elf[4] = 2
        elf[18] = 0x3E  # EM_X86_64
        bad_mod.write_bytes(bytes(elf))
        with self.assertRaises(sp.PatchError):
            self._patch(make_stock_apk(self.tmp / "stock.apk"), out, mods=[bad_mod])

        stock = make_stock_apk(self.tmp / "stock.apk")
        # Refuses to reuse the stock package without keep_package.
        with self.assertRaises(sp.PatchError):
            self._patch(stock, out, new_package="com.gamepresence")
        # Invalid explicit package name.
        with self.assertRaises(sp.PatchError):
            self._patch(stock, out, new_package="nodots")
        # Input == output.
        with self.assertRaises(sp.PatchError):
            self._patch(stock, stock)

        # Patching an already patched APK must fail.
        patched = self.tmp / "patched.apk"
        self._patch(stock, patched)
        with self.assertRaises(sp.PatchError) as ctx:
            self._patch(patched, self.tmp / "double.apk")
        self.assertIn("already", str(ctx.exception).lower())

    def test_signed_patch_with_generated_keystore(self):
        keytool = shutil.which("keytool")
        apksigner = sp.find_android_build_tool("apksigner")
        if not keytool or not apksigner:
            self.skipTest("keytool/apksigner not available")

        stock = make_stock_apk(self.tmp / "stock.apk")
        out = self.tmp / "signed.apk"
        result = self._patch(stock, out)

        keystore = self.tmp / "keys" / "surfloader.jks"
        sp.ensure_keystore(keystore, "surfloader", "surfloader", "surfloader")
        self.assertTrue(keystore.is_file())
        sp.sign_apk(out, keystore, "surfloader", "surfloader", "surfloader", apksigner=apksigner)

        verify = subprocess.run(
            [apksigner, "verify", "--verbose", "--print-certs", str(out)],
            capture_output=True, text=True,
        )
        self.assertEqual(verify.returncode, 0, verify.stdout + verify.stderr)
        self.assertIn("Verified using v1 scheme", verify.stdout)
        self.assertIn("Verifies", verify.stdout)

        # Inspect CLI agrees that the APK is patched.
        proc = subprocess.run(
            [os.sys.executable, str(PROJECT_ROOT / "patcher" / "surfpatcher.py"),
             "inspect", str(out)],
            capture_output=True, text=True,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("package     : com.gamepresence.surfloader", proc.stdout)
        self.assertIn("surfloader: patched", proc.stdout)


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""SurfLoader desktop patcher.

Takes a stock Subway Surfers APK, injects libsurfloader.so + embedded mods
under lib/arm64-v8a/, adds bootstrap.dex and patches AndroidManifest.xml, then
zipaligns and signs (v1/v2/v3) the result with apksigner.

Usage:
    python3 surfpatcher.py patch --input stock.apk --output patched.apk \
        --keystore keys/surfloader.jks --ks-pass surfloader \
        --key-alias surfloader --key-pass surfloader
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence

sys.path.insert(0, str(Path(__file__).resolve().parent))

from axml import AxmlError, parse_axml, serialize_axml  # noqa: E402
from manifest import ManifestPatchReport, patch_manifest  # noqa: E402

PROJECT_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DIST = PROJECT_ROOT / "dist"
EMBEDDED_LIB_DIR = "lib/arm64-v8a/"
LOADER_LIB_NAME = "libsurfloader.so"
EMBEDDED_MOD_PREFIX = "libslmod_"
BOOTSTRAP_CLASS = "dev.surfloader.bootstrap.BootstrapProvider"
DEFAULT_KEY_ALIAS = "surfloader"
DEFAULT_PASSWORD = "surfloader"


class PatchError(Exception):
    """Raised for user-facing patching failures."""


@dataclass
class PatchResult:
    output: Path
    package_name: str
    stock_package: str
    dex_entry: str
    embedded_mods: List[str] = field(default_factory=list)
    manifest_report: Optional[ManifestPatchReport] = None
    signed: bool = False
    sha256: str = ""


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------


def default_new_package(stock_package: str) -> str:
    """Companion package ID used for side-by-side installs.

    Stable across game updates so the patched app can be updated in place.
    """
    return stock_package + ".surfloader"


def find_android_build_tool(name: str, explicit: Optional[str] = None) -> Optional[str]:
    if explicit:
        return explicit if os.path.isfile(explicit) and os.access(explicit, os.X_OK) else None
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/config/android-sdk"
    build_tools = Path(sdk) / "build-tools"
    if build_tools.is_dir():
        versions = sorted((p for p in build_tools.iterdir() if p.is_dir()), key=lambda p: p.name, reverse=True)
        for version_dir in versions:
            candidate = version_dir / name
            if candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)
    return shutil.which(name)


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fp:
        for chunk in iter(lambda: fp.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _validate_arm64_elf(path: Path) -> None:
    with path.open("rb") as fp:
        header = fp.read(20)
    if len(header) < 20 or header[:4] != b"\x7fELF":
        raise PatchError("%s is not an ELF shared library" % path)
    if header[4] != 2:
        raise PatchError("%s is not a 64-bit (arm64-v8a) ELF" % path)
    machine = int.from_bytes(header[18:20], "little")
    if machine != 0xB7:
        raise PatchError("%s is not an AArch64 ELF (e_machine=0x%x)" % (path, machine))


def _validate_dex(path: Path) -> None:
    with path.open("rb") as fp:
        magic = fp.read(4)
    if magic != b"dex\n":
        raise PatchError("%s is not a DEX file" % path)


def _embedded_lib_entry_name(filename: str) -> str:
    base = os.path.basename(filename)
    if not base.endswith(".so"):
        raise PatchError("mod %s must be a .so file" % filename)
    if not base.startswith(EMBEDDED_MOD_PREFIX):
        base = EMBEDDED_MOD_PREFIX + base[len("lib"):] if base.startswith("lib") else EMBEDDED_MOD_PREFIX + base
    if "/" in base or "\\" in base or base in (".so", EMBEDDED_MOD_PREFIX + ".so"):
        raise PatchError("invalid mod filename %s" % filename)
    return EMBEDDED_LIB_DIR + base


def _is_signature_file(name: str) -> bool:
    if not name.startswith("META-INF/"):
        return False
    base = name[len("META-INF/"):]
    if "/" in base:
        return False
    upper = base.upper()
    return upper == "MANIFEST.MF" or upper.endswith((".SF", ".RSA", ".DSA", ".EC"))


def _is_dex_entry(name: str) -> bool:
    if not name.startswith("classes") or not name.endswith(".dex"):
        return False
    middle = name[len("classes"):-len(".dex")]
    return middle == "" or (middle.isdigit() and int(middle) >= 2)


def _next_dex_entry(names: Iterable[str]) -> str:
    numbers = [1]
    for name in names:
        if not _is_dex_entry(name):
            continue
        middle = name[len("classes"):-len(".dex")]
        numbers.append(1 if middle == "" else int(middle))
    highest = max(numbers)
    for index in range(1, highest + 1):
        if index not in numbers:
            return "classes%d.dex" % index if index >= 2 else "classes.dex"
    return "classes.dex" if (highest == 0) else "classes%d.dex" % (highest + 1)


RESOURCES_ENTRY = "resources.arsc"
ENVIRONMENT_BUILD_ENTRY = "assets/environments/environment_build.json"
GOOGLE_SERVICES_DESKTOP_ENTRY = "assets/google-services-desktop.json"

_CHUNK_RES_TABLE = 0x0002
_CHUNK_RES_TABLE_PACKAGE = 0x0200
_PACKAGE_HEADER_SIZE = 288
_PACKAGE_NAME_OFFSET = 12
_PACKAGE_NAME_BYTES = 128 * 2


def patch_resources_arsc(data: bytes, old_package: str, new_package: str) -> bytes:
    """Rename the application package inside resources.arsc.

    Unity resolves resources via getIdentifier(name, type, getPackageName());
    if ResTable_package.name still holds the stock package while the manifest
    uses the companion package, lookup returns 0 and Unity's player crashes
    with Resources$NotFoundException. The package name field is a fixed
    128-char UTF-16LE array, so the replacement does not resize the chunk.
    """
    if old_package == new_package:
        return data
    if len(new_package) >= 128:
        raise PatchError("package name is too long for resources.arsc: %s" % new_package)
    if len(data) < 12:
        raise PatchError("resources.arsc is truncated")
    table_type, header_size, _table_size, _package_count = struct.unpack_from("<HHII", data, 0)
    if table_type != _CHUNK_RES_TABLE or header_size < 12 or header_size > len(data):
        raise PatchError("resources.arsc has an invalid table header")

    out = bytearray(data)
    replacement = new_package.encode("utf-16le")
    patched = False
    offset = header_size
    while offset + 8 <= len(out):
        chunk_type, chunk_header_size, chunk_size = struct.unpack_from("<HHI", out, offset)
        if chunk_header_size < 8 or chunk_size < chunk_header_size or offset + chunk_size > len(out):
            raise PatchError("resources.arsc contains a truncated or invalid chunk")
        if chunk_type == _CHUNK_RES_TABLE_PACKAGE:
            if chunk_size < _PACKAGE_HEADER_SIZE:
                raise PatchError("resources.arsc package chunk is truncated")
            name_start = offset + _PACKAGE_NAME_OFFSET
            raw = bytes(out[name_start:name_start + _PACKAGE_NAME_BYTES])
            name = raw.decode("utf-16le", "ignore").split("\x00", 1)[0]
            if name == old_package:
                out[name_start:name_start + _PACKAGE_NAME_BYTES] = (
                    replacement + b"\x00" * (_PACKAGE_NAME_BYTES - len(replacement))
                )
                patched = True
        offset += chunk_size
    if not patched:
        raise PatchError("resources.arsc has no package named %s" % old_package)
    return bytes(out)


def read_resources_package_name(data: bytes) -> Optional[str]:
    """Returns the first ResTable_package.name in resources.arsc."""
    if len(data) < 12:
        return None
    table_type, header_size = struct.unpack_from("<HH", data, 0)
    if table_type != _CHUNK_RES_TABLE or header_size < 12 or header_size > len(data):
        return None
    offset = header_size
    while offset + 8 <= len(data):
        chunk_type, chunk_header_size, chunk_size = struct.unpack_from("<HHI", data, offset)
        if chunk_header_size < 8 or chunk_size < chunk_header_size or offset + chunk_size > len(data):
            return None
        if chunk_type == _CHUNK_RES_TABLE_PACKAGE and chunk_size >= _PACKAGE_HEADER_SIZE:
            start = offset + _PACKAGE_NAME_OFFSET
            raw = data[start:start + _PACKAGE_NAME_BYTES]
            return raw.decode("utf-16le", "ignore").split("\x00", 1)[0]
        offset += chunk_size
    return None


def _replace_json_string_value(text: str, key: str, old_value: str, new_value: str) -> str:
    pattern = re.compile(r'("%s"\s*:\s*")%s(")' % (re.escape(key), re.escape(old_value)))
    return pattern.sub(lambda m: m.group(1) + new_value + m.group(2), text)


def patch_packaged_asset(name: str, data: bytes, old_package: str, new_package: str) -> bytes:
    """Keep Unity environment / Firebase identifiers in sync with the new package."""
    if old_package == new_package:
        return data
    text = data.decode("utf-8")
    if name == ENVIRONMENT_BUILD_ENTRY:
        patched = _replace_json_string_value(text, "androidApplicationIdentifier", old_package, new_package)
    elif name == GOOGLE_SERVICES_DESKTOP_ENTRY:
        patched = _replace_json_string_value(text, "package_name", old_package, new_package)
    else:
        return data
    if patched == text:
        return data
    return patched.encode("utf-8")


def _select_default_mods(dist: Path) -> List[Path]:
    """Bundled mods shipped by default (none unless explicitly staged)."""
    lib_dir = dist / "bundled-mods" / "arm64-v8a"
    if not lib_dir.is_dir():
        return []
    return sorted(p for p in lib_dir.iterdir() if p.name.startswith(EMBEDDED_MOD_PREFIX) and p.name.endswith(".so"))


# ---------------------------------------------------------------------------
# Core patch operation
# ---------------------------------------------------------------------------


def _patch_manifest_bytes(raw: bytes, new_package: Optional[str], allow_keep_package: bool) -> tuple:
    try:
        doc = parse_axml(raw)
    except AxmlError as exc:
        raise PatchError("failed to parse AndroidManifest.xml: %s" % exc) from exc

    root = doc.root
    stock_package = root.get_string("package", namespace="") or root.get_string("package")
    if not stock_package:
        raise PatchError("AndroidManifest.xml has no package attribute")

    app = root.first("application")
    if app is None:
        raise PatchError("AndroidManifest.xml has no <application> element")
    for provider in app.find_all("provider"):
        if provider.get_string("name") == BOOTSTRAP_CLASS:
            raise PatchError("input APK already contains the SurfLoader bootstrap provider")

    if new_package is None:
        new_package = stock_package if allow_keep_package else default_new_package(stock_package)
    if new_package == stock_package and not allow_keep_package:
        raise PatchError("refusing to reuse the stock package ID without --keep-package")
    if not new_package or any(not part for part in new_package.split(".")) or len(new_package.split(".")) < 2:
        raise PatchError("invalid package name: %r" % new_package)

    provider_authority = new_package + ".bootstrap"
    report = patch_manifest(
        doc,
        new_package=new_package,
        provider_class=BOOTSTRAP_CLASS,
        provider_authority=provider_authority,
        add_bootstrap=True,
        force_extract_native_libs=True,
    )
    try:
        patched = serialize_axml(doc)
    except AxmlError as exc:
        raise PatchError("failed to serialize AndroidManifest.xml: %s" % exc) from exc
    return patched, report, stock_package


def build_patched_apk(
    input_apk: Path,
    output_apk: Path,
    *,
    dist: Path = DEFAULT_DIST,
    loader: Optional[Path] = None,
    bootstrap: Optional[Path] = None,
    mods: Optional[Sequence[Path]] = None,
    keep_package: bool = False,
    new_package: Optional[str] = None,
) -> PatchResult:
    input_apk = Path(input_apk).resolve()
    output_apk = Path(output_apk).resolve()
    dist = Path(dist).resolve()
    if not input_apk.is_file():
        raise PatchError("input APK not found: %s" % input_apk)
    if input_apk == output_apk:
        raise PatchError("output APK must be different from input APK")
    if not output_apk.parent.is_dir():
        raise PatchError("output directory does not exist: %s" % output_apk.parent)

    loader = Path(loader).resolve() if loader else dist / "arm64-v8a" / LOADER_LIB_NAME
    bootstrap = Path(bootstrap).resolve() if bootstrap else dist / "bootstrap.dex"
    if not loader.is_file():
        raise PatchError("loader library not found: %s" % loader)
    if not bootstrap.is_file():
        raise PatchError("bootstrap dex not found: %s" % bootstrap)
    _validate_arm64_elf(loader)
    _validate_dex(bootstrap)

    mod_paths: List[Path] = []
    if mods is None:
        mod_paths = _select_default_mods(dist)
    else:
        for mod in mods:
            mod_path = Path(mod).resolve()
            if not mod_path.is_file():
                raise PatchError("mod not found: %s" % mod_path)
            _validate_arm64_elf(mod_path)
            mod_paths.append(mod_path)

    mod_entries: Dict[str, Path] = {}
    for mod in mod_paths:
        entry = _embedded_lib_entry_name(mod.name)
        if entry in mod_entries:
            raise PatchError("duplicate embedded mod name: %s" % entry)
        mod_entries[entry] = mod

    with zipfile.ZipFile(input_apk, "r") as zin:
        infos = zin.infolist()
        names = [info.filename for info in infos]
        name_set = set(names)

        if "AndroidManifest.xml" not in name_set:
            raise PatchError("input is not an APK (AndroidManifest.xml missing)")
        if "classes.dex" not in name_set:
            raise PatchError("input APK has no classes.dex")
        if RESOURCES_ENTRY not in name_set:
            raise PatchError("input APK has no resources.arsc")
        if not any(n.startswith(EMBEDDED_LIB_DIR) for n in names):
            raise PatchError("input APK has no lib/arm64-v8a/ libraries; use a universal or arm64-v8a base APK")
        if EMBEDDED_LIB_DIR + LOADER_LIB_NAME in name_set or any(
            n.startswith(EMBEDDED_LIB_DIR + EMBEDDED_MOD_PREFIX) for n in names
        ):
            raise PatchError("input APK already contains SurfLoader libraries")
        dex_entry = _next_dex_entry(names)
        if dex_entry in name_set:
            raise PatchError("internal error: dex entry %s already exists" % dex_entry)

        raw_manifest = zin.read("AndroidManifest.xml")
        manifest_bytes, report, stock_package = _patch_manifest_bytes(
            raw_manifest, new_package=new_package, allow_keep_package=keep_package
        )
        arsc_bytes = patch_resources_arsc(
            zin.read(RESOURCES_ENTRY), stock_package, report.new_package
        )

        temp_fd, temp_name = tempfile.mkstemp(prefix=".surfloader-", suffix=".apk", dir=str(output_apk.parent))
        os.close(temp_fd)
        temp_path = Path(temp_name)
        try:
            skip_names = {"AndroidManifest.xml", dex_entry}
            with zipfile.ZipFile(temp_path, "w", allowZip64=True) as zout:
                for info in infos:
                    name = info.filename
                    if name in skip_names or _is_signature_file(name):
                        continue
                    # Target arm64-v8a only; drop other ABIs from universal APKs.
                    if name.startswith("lib/") and not name.startswith(EMBEDDED_LIB_DIR):
                        continue
                    data = zin.read(info)
                    if name == RESOURCES_ENTRY:
                        data = arsc_bytes
                    elif name in (ENVIRONMENT_BUILD_ENTRY, GOOGLE_SERVICES_DESKTOP_ENTRY):
                        data = patch_packaged_asset(name, data, stock_package, report.new_package)
                    is_stored = info.compress_type == zipfile.ZIP_STORED
                    if name.endswith(".arsc"):
                        is_stored = True
                    new_info = zipfile.ZipInfo(name, date_time=info.date_time)
                    new_info.compress_type = zipfile.ZIP_STORED if is_stored else zipfile.ZIP_DEFLATED
                    new_info.external_attr = info.external_attr
                    new_info.internal_attr = info.internal_attr
                    new_info.create_system = info.create_system
                    new_info.comment = info.comment
                    zout.writestr(new_info, data)

                def add_bytes(name: str, data: bytes, stored: bool) -> None:
                    new_info = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
                    new_info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
                    new_info.external_attr = 0o644 << 16
                    zout.writestr(new_info, data)

                add_bytes("AndroidManifest.xml", manifest_bytes, stored=False)
                add_bytes(dex_entry, bootstrap.read_bytes(), stored=False)
                add_bytes(EMBEDDED_LIB_DIR + LOADER_LIB_NAME, loader.read_bytes(), stored=True)
                for entry, mod_path in sorted(mod_entries.items()):
                    add_bytes(entry, mod_path.read_bytes(), stored=True)

            aligned_path = temp_path.with_name(temp_path.stem + "-aligned.apk")
            try:
                zipalign = find_android_build_tool("zipalign")
                if zipalign is None:
                    raise PatchError("zipalign not found; set ANDROID_HOME or install Android build-tools")
                _run_zipalign(zipalign, temp_path, aligned_path)
                os.replace(aligned_path, output_apk)
            finally:
                if aligned_path.exists():
                    aligned_path.unlink()
        finally:
            if temp_path.exists():
                temp_path.unlink()

    return PatchResult(
        output=output_apk,
        package_name=report.new_package,
        stock_package=stock_package,
        dex_entry=dex_entry,
        embedded_mods=sorted(os.path.basename(e) for e in mod_entries),
        manifest_report=report,
        signed=False,
        sha256=sha256_of(output_apk),
    )


def _run_zipalign(zipalign: str, input_apk: Path, output_apk: Path) -> None:
    if output_apk.exists():
        output_apk.unlink()
    cmd = [zipalign, "-f"]
    try:
        probe = subprocess.run([zipalign, "-h"], capture_output=True, text=True, timeout=20)
        help_output = (probe.stdout or "") + (probe.stderr or "")
    except (OSError, subprocess.SubprocessError):
        help_output = ""
    if "-P" in help_output:
        cmd.extend(["-P", "16"])
    cmd.extend(["4", str(input_apk), str(output_apk)])
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0 or not output_apk.is_file():
        raise PatchError("zipalign failed: %s" % (proc.stderr.strip() or proc.stdout.strip()))


def ensure_keystore(keystore: Path, alias: str, store_pass: str, key_pass: str) -> None:
    if keystore.exists():
        return
    keytool = shutil.which("keytool")
    if keytool is None:
        raise PatchError("keystore %s does not exist and keytool is not on PATH" % keystore)
    keystore.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        keytool,
        "-genkeypair",
        "-keystore", str(keystore),
        "-storetype", "PKCS12",
        "-alias", alias,
        "-keyalg", "RSA",
        "-keysize", "2048",
        "-validity", "10000",
        "-storepass", store_pass,
        "-keypass", key_pass,
        "-dname", "CN=SurfLoader, OU=Mods, O=SurfLoader, C=US",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise PatchError("keytool failed to create keystore: %s" % (proc.stderr.strip() or proc.stdout.strip()))


def sign_apk(
    apk: Path,
    keystore: Path,
    alias: str,
    store_pass: str,
    key_pass: str,
    apksigner: Optional[str] = None,
) -> None:
    tool = find_android_build_tool("apksigner", apksigner)
    if tool is None:
        raise PatchError("apksigner not found; set ANDROID_HOME or install Android build-tools")
    temp_fd, temp_name = tempfile.mkstemp(prefix=".surfloader-signed-", suffix=".apk", dir=str(apk.parent))
    os.close(temp_fd)
    temp_path = Path(temp_name)
    try:
        cmd = [
            tool,
            "sign",
            "--ks", str(keystore),
            "--ks-key-alias", alias,
            "--ks-pass", "pass:" + store_pass,
            "--key-pass", "pass:" + key_pass,
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            "--out", str(temp_path),
            str(apk),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True)
        if proc.returncode != 0:
            detail = (proc.stderr.strip() or proc.stdout.strip())
            raise PatchError("apksigner sign failed: %s" % detail)
        verify = subprocess.run([tool, "verify", "--verbose", str(temp_path)], capture_output=True, text=True)
        if verify.returncode != 0:
            raise PatchError("apksigner verify failed: %s" % (verify.stderr.strip() or verify.stdout.strip()))
        os.replace(temp_path, apk)
    finally:
        if temp_path.exists():
            temp_path.unlink()


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="surfpatcher.py",
        description="Patch a stock Subway Surfers APK with SurfLoader (arm64-v8a).",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    patch = sub.add_parser("patch", help="inject the loader into a stock APK and sign it")
    patch.add_argument("-i", "--input", required=True, type=Path, help="stock Subway Surfers APK")
    patch.add_argument("-o", "--output", required=True, type=Path, help="patched APK to write")
    patch.add_argument("--dist", type=Path, default=DEFAULT_DIST, help="directory with built loader assets (default: dist)")
    patch.add_argument("--loader", type=Path, help="override libsurfloader.so path")
    patch.add_argument("--bootstrap", type=Path, help="override bootstrap.dex path")
    patch.add_argument("--mod", action="append", type=Path, default=None, help="extra embedded mod .so (repeatable); replaces defaults when any --mod is given")
    patch.add_argument("--no-mods", action="store_true", help="inject no embedded mods")
    patch.add_argument("--keep-package", action="store_true", help="keep the stock package ID (cannot be installed alongside the stock app unless signatures match)")
    patch.add_argument("--package", dest="new_package", help="explicit package name for the patched APK (default: <stock>.surfloader)")
    patch.add_argument("--keystore", type=Path, help="JKS/PKCS12 keystore used to sign the APK")
    patch.add_argument("--ks-pass", default=DEFAULT_PASSWORD, help="keystore password")
    patch.add_argument("--key-alias", default=DEFAULT_KEY_ALIAS, help="key alias")
    patch.add_argument("--key-pass", default=DEFAULT_PASSWORD, help="key password")
    patch.add_argument("--generate-keystore", action="store_true", help="create --keystore with keytool if it does not exist")
    patch.add_argument("--unsigned", action="store_true", help="skip signing (output is only zipaligned)")
    patch.add_argument("--apksigner", help="explicit path to apksigner")

    inspect = sub.add_parser("inspect", help="print package/version info from an APK manifest")
    inspect.add_argument("apk", type=Path)

    info = sub.add_parser("version", help="print patcher version")
    info.set_defaults(command="version")
    return parser


def cmd_patch(args: argparse.Namespace) -> int:
    try:
        mods: Optional[Sequence[Path]]
        if args.no_mods:
            mods = []
        elif args.mod:
            mods = list(args.mod)
        else:
            mods = None

        result = build_patched_apk(
            args.input,
            args.output,
            dist=args.dist,
            loader=args.loader,
            bootstrap=args.bootstrap,
            mods=mods,
            keep_package=args.keep_package,
            new_package=args.new_package,
        )
        if not args.unsigned:
            if args.keystore is None:
                raise PatchError("--keystore is required unless --unsigned is used")
            store_pass = args.ks_pass
            key_pass = args.key_pass
            if args.generate_keystore:
                ensure_keystore(args.keystore, args.key_alias, store_pass, key_pass)
            if not args.keystore.is_file():
                raise PatchError("keystore not found: %s (pass --generate-keystore to create it)" % args.keystore)
            sign_apk(result.output, args.keystore, args.key_alias, store_pass, key_pass, apksigner=args.apksigner)
            result.signed = True
            result.sha256 = sha256_of(result.output)
    except PatchError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1

    report = result.manifest_report
    print("patched APK: %s" % result.output)
    print("  stock package : %s" % result.stock_package)
    print("  package       : %s%s" % (result.package_name, " (companion/renamed)" if report and report.package_renamed else " (same as stock)"))
    print("  bootstrap dex : %s" % result.dex_entry)
    print("  embedded mods : %s" % (", ".join(result.embedded_mods) if result.embedded_mods else "(none)"))
    if report:
        print("  manifest      : provider_added=%s permissions_renamed=%d authorities_renamed=%d components_rewritten=%d" % (
            report.provider_added, report.renamed_permissions, report.renamed_authorities, report.rewritten_components))
    print("  signed        : %s" % ("yes (v1/v2/v3)" if result.signed else "no"))
    print("  sha256        : %s" % result.sha256)
    return 0


def cmd_inspect(args: argparse.Namespace) -> int:
    apk = args.apk
    if not apk.is_file():
        print("error: APK not found: %s" % apk, file=sys.stderr)
        return 1
    with zipfile.ZipFile(apk, "r") as zf:
        doc = parse_axml(zf.read("AndroidManifest.xml"))
        root = doc.root
        package = root.get_string("package", namespace="") or root.get_string("package")
        version_name = root.get_string("versionName")
        version_code = root.get_string("versionCode")
        app = root.first("application")
        providers = [] if app is None else [p.get_string("name") for p in app.find_all("provider")]
        libs = [i.filename for i in zf.infolist() if i.filename.startswith(EMBEDDED_LIB_DIR)]
        print("package     : %s" % package)
        print("versionName : %s" % version_name)
        print("versionCode : %s" % version_code)
        print("providers   : %d" % len(providers))
        print("arm64 libs  : %d (%s)" % (len(libs), ", ".join(os.path.basename(x) for x in libs[:8]) + (" ..." if len(libs) > 8 else "")))
        compiled_provider = any(name == BOOTSTRAP_CLASS for name in providers)
        print("surfloader: %s" % ("patched" if compiled_provider else "not patched"))
    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.command == "patch":
        return cmd_patch(args)
    if args.command == "inspect":
        return cmd_inspect(args)
    if args.command == "version":
        print("SurfLoader patcher 0.1.11")
        return 0
    parser.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())

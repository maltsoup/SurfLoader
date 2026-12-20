"""Manifest transformations for a patched SurfLoader APK.

The stock manifest is edited in place (in the AXML DOM):

* An unexported bootstrap ``<provider>`` is inserted as the first child of
  ``<application>`` so Android constructs it during process startup.
* ``android:extractNativeLibs="true"`` is forced so the loader and embedded mods
  (packaged under ``lib/arm64-v8a/``) are extracted into the read-only native
  library directory on every supported Android version.
* Optionally the package is renamed to a companion ID so the patched game can
  be installed side by side with the stock app. All package-scoped identifiers
  (relative component names, provider authorities, task affinities, process
  names, declared permission names and their references) are rewritten with the
  new package, while Java/Kotlin class names stay untouched.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional

from axml import (
    ANDROID_NS,
    TYPE_INT_BOOLEAN,
    TYPE_STRING,
    XmlAttr,
    XmlDocument,
    XmlElement,
)

COMPONENT_TAGS = {
    "application",
    "activity",
    "activity-alias",
    "service",
    "receiver",
    "provider",
    "instrumentation",
}

PERMISSION_DECLARATION_TAGS = {"permission", "permission-group", "permission-tree"}
PERMISSION_REFERENCE_ATTRS = {"permission", "readPermission", "writePermission"}


@dataclass
class ManifestPatchReport:
    old_package: str
    new_package: str
    package_renamed: bool
    provider_added: bool
    renamed_permissions: int = 0
    renamed_authorities: int = 0
    rewritten_components: int = 0
    rewrite_details: List[str] = field(default_factory=list)


def _string_attr(name: str, value: str, namespace: str = ANDROID_NS) -> XmlAttr:
    return XmlAttr(
        namespace=namespace,
        name=name,
        raw_value=None,
        value_type=TYPE_STRING,
        value_data=0,
        value_string=value,
    )


def _bool_attr(name: str, value: bool, namespace: str = ANDROID_NS) -> XmlAttr:
    return XmlAttr(
        namespace=namespace,
        name=name,
        raw_value=None,
        value_type=TYPE_INT_BOOLEAN,
        value_data=0xFFFFFFFF if value else 0,
    )


def _qualify_class_name(name: str, package: str) -> str:
    if name.startswith("."):
        return package + name
    if "." not in name:
        return package + "." + name
    return name


def _rename_package_symbol(value: str, old_package: str, new_package: str) -> str:
    """Rewrites identifiers that belong to ``old_package``.

    Empty values and private ":" names are preserved. Other non-empty values
    are prefixed with ``new_package`` so that global identifiers such as
    provider authorities stay unique when the patched app is installed next to
    the stock app (``INSTALL_FAILED_CONFLICTING_PROVIDER``).
    """
    if not value:
        return value
    if value.startswith(":"):
        return value
    if value == old_package:
        return new_package
    if value.startswith(old_package + "."):
        return new_package + value[len(old_package):]
    return new_package + "." + value


def _rename_authorities(value: str, old_package: str, new_package: str) -> str:
    parts = [part.strip() for part in value.split(";") if part.strip()]
    return ";".join(_rename_package_symbol(part, old_package, new_package) for part in parts)


def _rename_process(value: str, old_package: str, new_package: str) -> str:
    if not value:
        return value
    if value.startswith(":"):
        return value
    if value == old_package or value.startswith(old_package + ":"):
        return new_package + value[len(old_package):]
    return value


def _rewrite_attr(element: XmlElement, name: str, transform) -> Optional[str]:
    """Rewrites a string attribute in place. Returns a description if changed."""
    attr = element.get_attr(name)
    if attr is None or attr.value_type != TYPE_STRING:
        return None
    old_value = attr.value_string if attr.value_string is not None else attr.raw_value
    if old_value is None:
        return None
    new_value = transform(old_value)
    if new_value == old_value:
        return None
    attr.set_string(new_value)
    return "%s %s -> %s" % (element.name, old_value, new_value)


def find_bootstrap_provider(app: XmlElement, provider_class: str) -> Optional[XmlElement]:
    for provider in app.find_all("provider"):
        if provider.get_string("name") == provider_class:
            return provider
    return None


def patch_manifest(
    doc: XmlDocument,
    new_package: str,
    provider_class: str,
    provider_authority: str,
    *,
    add_bootstrap: bool = True,
    force_extract_native_libs: bool = True,
) -> ManifestPatchReport:
    root = doc.root
    if root.name != "manifest":
        raise ValueError("AXML root is <%s>, expected <manifest>" % root.name)
    old_package = root.get_string("package", namespace="")
    if not old_package:
        old_package = root.get_string("package")
    if not old_package:
        raise ValueError("manifest has no package attribute")

    report = ManifestPatchReport(
        old_package=old_package,
        new_package=new_package,
        package_renamed=new_package != old_package,
        provider_added=False,
    )

    # Find <application> early; it is also the insertion point for our provider.
    applications = root.find_all("application")
    if not applications:
        raise ValueError("manifest has no <application> element")
    if len(applications) > 1:
        raise ValueError("manifest has multiple <application> elements")
    app = applications[0]

    if report.package_renamed:
        _rename_package_scoped_identifiers(root, app, old_package, new_package, report)
        root.set_attr(_string_attr("package", new_package, namespace=""))

    if force_extract_native_libs:
        app.set_attr(_bool_attr("extractNativeLibs", True))

    if add_bootstrap and find_bootstrap_provider(app, provider_class) is None:
        provider = XmlElement(namespace="", name="provider")
        provider.set_attr(_string_attr("name", provider_class))
        provider.set_attr(_string_attr("authorities", provider_authority))
        provider.set_attr(_bool_attr("exported", False))
        app.children.insert(0, provider)
        report.provider_added = True

    return report


def _rename_package_scoped_identifiers(
    root: XmlElement,
    app: XmlElement,
    old_package: str,
    new_package: str,
    report: ManifestPatchReport,
) -> None:
    old_prefix = old_package + "."

    # 1. Collect permissions declared by the app. They must be renamed too,
    #    otherwise installing next to the stock app fails with
    #    INSTALL_FAILED_DUPLICATE_PERMISSION.
    permission_map: Dict[str, str] = {}
    for element in root.find_all("permission") + root.find_all("permission-group") + root.find_all("permission-tree"):
        if element.name not in PERMISSION_DECLARATION_TAGS:
            continue
        old_name = element.get_string("name")
        if not old_name:
            continue
        permission_map[old_name] = _rename_package_symbol(old_name, old_package, new_package)
    report.renamed_permissions = len(permission_map)

    def rename_authority_attr(element: XmlElement) -> None:
        attr = element.get_attr("authorities")
        if attr is None or attr.value_type != TYPE_STRING:
            return
        old_value = attr.value_string if attr.value_string is not None else attr.raw_value
        if old_value is None:
            return
        new_value = _rename_authorities(old_value, old_package, new_package)
        if new_value != old_value:
            attr.set_string(new_value)
            report.renamed_authorities += 1

    def rename_permission_reference(element: XmlElement) -> None:
        for attr in element.attributes:
            if attr.namespace != ANDROID_NS:
                continue
            if element.name.startswith("uses-permission") and attr.name == "name":
                pass
            elif attr.name not in PERMISSION_REFERENCE_ATTRS:
                continue
            value = attr.as_string() if attr.value_type == TYPE_STRING else None
            if value is None:
                continue
            mapped = permission_map.get(value)
            if mapped is not None:
                attr.set_string(mapped)

    def visit(element: XmlElement) -> None:
        name = element.name

        # Component class names that are relative to the manifest package must
        # be expanded before the package changes.
        if name in COMPONENT_TAGS:
            class_attrs = ["name"]
            if name == "activity":
                class_attrs.append("parentActivityName")
            elif name == "activity-alias":
                class_attrs.append("targetActivity")
            elif name == "application":
                class_attrs.extend(["backupAgent", "appComponentFactory", "manageSpaceActivity"])
            for attr_name in class_attrs:
                changed = _rewrite_attr(
                    element, attr_name, lambda value: _qualify_class_name(value, old_package)
                )
                if changed:
                    report.rewritten_components += 1
                    report.rewrite_details.append(changed)

        if name == "instrumentation":
            changed = _rewrite_attr(element, "targetPackage", lambda value: new_package if value == old_package else value)
            if changed:
                report.rewrite_details.append(changed)

        # <queries><package android:name="..."/></queries> may reference self.
        if name == "package":
            changed = _rewrite_attr(element, "name", lambda value: new_package if value == old_package else value)
            if changed:
                report.rewrite_details.append(changed)

        # Permission declarations and references.
        if name in PERMISSION_DECLARATION_TAGS:
            changed = _rewrite_attr(element, "name", lambda value: permission_map.get(value, value))
            if changed:
                report.rewrite_details.append(changed)
        rename_permission_reference(element)

        # Provider authorities.
        if name == "provider":
            rename_authority_attr(element)

        # Task affinity / process names.
        changed = _rewrite_attr(
            element, "taskAffinity", lambda value: _rename_package_symbol(value, old_package, new_package)
        )
        if changed:
            report.rewrite_details.append(changed)

        changed = _rewrite_attr(
            element, "process", lambda value: _rename_process(value, old_package, new_package)
        )
        if changed:
            report.rewrite_details.append(changed)

        for child in element.children:
            if isinstance(child, XmlElement):
                visit(child)

    visit(root)
    # Any permission references using the old package prefix without being
    # declared in this manifest cannot be safely renamed; leave them alone.
    _ = old_prefix

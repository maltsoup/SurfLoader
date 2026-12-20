"""Manifest patch tests, including package-rename identifier rewriting."""

from __future__ import annotations

import unittest

from _util import fixture_manifest_bytes

from axml import (
    ANDROID_NS,
    TYPE_INT_DEC,
    TYPE_STRING,
    XmlAttr,
    XmlDocument,
    XmlElement,
    parse_axml,
    serialize_axml,
)
from manifest import patch_manifest

BOOTSTRAP = "dev.surfloader.bootstrap.BootstrapProvider"


def sattr(name: str, value: str, namespace: str = ANDROID_NS) -> XmlAttr:
    return XmlAttr(namespace, name, None, TYPE_STRING, 0, value)


def element(name: str, attrs=None, children=None) -> XmlElement:
    el = XmlElement("", name)
    for attr in attrs or []:
        el.set_attr(attr)
    for child in children or []:
        el.children.append(child)
    return el


def rename_document() -> XmlDocument:
    root = element("manifest", [sattr("package", "com.example.game", namespace="")])
    root.set_attr(XmlAttr(ANDROID_NS, "versionName", None, TYPE_STRING, 0, "1.2.3"))
    root.children.append(element("permission", [sattr("name", "com.example.game.permission.C2D")]))
    root.children.append(element("permission", [sattr("name", "com.example.game.permission.OTHER")]))
    root.children.append(element("uses-permission", [sattr("name", "com.example.game.permission.C2D")]))
    root.children.append(element("uses-permission", [sattr("name", "android.permission.INTERNET")]))
    root.children.append(element("queries", children=[
        element("package", [sattr("name", "com.example.game")]),
        element("package", [sattr("name", "com.other.app")]),
    ]))

    app = element("application", [
        sattr("name", ".GameApp"),
        sattr("backupAgent", ".BackupAgent"),
        sattr("appComponentFactory", ".Factory"),
        sattr("manageSpaceActivity", ".Manage"),
        sattr("process", "com.example.game:game"),
        sattr("taskAffinity", "com.example.game"),
    ])
    app.children.append(element("activity", [
        sattr("name", ".MainActivity"),
        sattr("parentActivityName", ".ParentActivity"),
        sattr("taskAffinity", ":inner"),
    ]))
    app.children.append(element("activity-alias", [
        sattr("name", ".Alias"),
        sattr("targetActivity", ".MainActivity"),
    ]))
    app.children.append(element("service", [
        sattr("name", "com.example.game.Svc"),
        sattr("process", ":svc"),
        sattr("permission", "com.example.game.permission.C2D"),
    ]))
    app.children.append(element("receiver", [
        sattr("name", "BootReceiver"),
        sattr("taskAffinity", ""),
        sattr("process", ""),
    ]))
    app.children.append(element("provider", [
        sattr("name", ".MyProvider"),
        sattr("authorities", "com.example.game.provider;com.example.game.fileprovider;com.facebook.app.FacebookContentProvider123"),
        sattr("readPermission", "com.example.game.permission.C2D"),
        sattr("writePermission", "com.example.game.permission.OTHER"),
    ]))
    root.children.append(app)
    root.children.append(element("instrumentation", [
        sattr("name", ".TestRunner"),
        sattr("targetPackage", "com.example.game"),
    ]))
    return XmlDocument(root=root, namespaces=list(parse_axml(fixture_manifest_bytes()).namespaces))


class ManifestPatchTest(unittest.TestCase):
    def test_patch_real_manifest_absent_attrs(self):
        doc = parse_axml(fixture_manifest_bytes())
        report = patch_manifest(
            doc,
            new_package="com.gamepresence.surfloader",
            provider_class=BOOTSTRAP,
            provider_authority="com.gamepresence.surfloader.bootstrap",
        )
        self.assertTrue(report.package_renamed)
        self.assertTrue(report.provider_added)
        self.assertEqual(report.old_package, "com.gamepresence")
        self.assertEqual(doc.root.get_string("package", namespace=""), "com.gamepresence.surfloader")

        app = doc.root.first("application")
        self.assertEqual(app.get_string("extractNativeLibs"), "true")
        # Bootstrap provider is inserted as the first child of <application>.
        first = app.children[0]
        self.assertIsInstance(first, XmlElement)
        self.assertEqual(first.name, "provider")
        self.assertEqual(first.get_string("name"), BOOTSTRAP)
        self.assertEqual(first.get_string("authorities"), "com.gamepresence.surfloader.bootstrap")
        self.assertEqual(first.get_string("exported"), "false")
        # Unexported provider still declares android:exported as a boolean.
        self.assertEqual(first.get_attr("exported").value_type, 0x12)
        # Absolute component names are untouched.
        self.assertEqual(app.get_string("name"), "com.gamepresence.App")
        self.assertEqual(app.find_all("activity")[0].get_string("name"), "com.gamepresence.MainActivity")
        # Unrelated <queries><package> entries are untouched.
        self.assertEqual([p.get_string("name") for p in doc.root.find_all("package")], ["com.discord"])

        # Serializes and parses back cleanly; applying again is idempotent (no duplicate provider).
        reparsed = parse_axml(serialize_axml(doc))
        again = patch_manifest(
            reparsed,
            new_package="com.gamepresence.surfloader",
            provider_class=BOOTSTRAP,
            provider_authority="com.gamepresence.surfloader.bootstrap",
        )
        self.assertFalse(again.provider_added)
        self.assertFalse(again.package_renamed)
        providers = [
            p for p in reparsed.root.first("application").find_all("provider")
            if p.get_string("name") == BOOTSTRAP
        ]
        self.assertEqual(len(providers), 1)

    def test_rename_package_scoped_identifiers(self):
        doc = rename_document()
        report = patch_manifest(
            doc,
            new_package="com.example.game.surfloader",
            provider_class=BOOTSTRAP,
            provider_authority="com.example.game.surfloader.bootstrap",
        )
        new = "com.example.game.surfloader"
        self.assertTrue(report.package_renamed)
        self.assertTrue(report.provider_added)
        self.assertEqual(report.renamed_permissions, 2)
        self.assertEqual(report.renamed_authorities, 1)
        self.assertGreaterEqual(report.rewritten_components, 9)

        # Roundtrip first so assertions run on serialized output.
        doc = parse_axml(serialize_axml(doc))
        root = doc.root
        self.assertEqual(root.get_string("package", namespace=""), new)

        permissions = {p.get_string("name") for p in root.find_all("permission")}
        self.assertEqual(permissions, {new + ".permission.C2D", new + ".permission.OTHER"})
        uses = [u.get_string("name") for u in root.find_all("uses-permission")]
        self.assertEqual(uses, [new + ".permission.C2D", "android.permission.INTERNET"])

        queries = root.first("queries")
        self.assertEqual([p.get_string("name") for p in queries.find_all("package")],
                         [new, "com.other.app"])

        app = root.first("application")
        self.assertEqual(app.get_string("name"), "com.example.game.GameApp")
        self.assertEqual(app.get_string("backupAgent"), "com.example.game.BackupAgent")
        self.assertEqual(app.get_string("appComponentFactory"), "com.example.game.Factory")
        self.assertEqual(app.get_string("manageSpaceActivity"), "com.example.game.Manage")
        self.assertEqual(app.get_string("process"), new + ":game")
        self.assertEqual(app.get_string("taskAffinity"), new)
        self.assertEqual(app.get_string("extractNativeLibs"), "true")

        activity = [c for c in app.children if isinstance(c, XmlElement) and c.name == "activity"][0]
        self.assertEqual(activity.get_string("name"), "com.example.game.MainActivity")
        self.assertEqual(activity.get_string("parentActivityName"), "com.example.game.ParentActivity")
        self.assertEqual(activity.get_string("taskAffinity"), ":inner")

        alias = [c for c in app.children if isinstance(c, XmlElement) and c.name == "activity-alias"][0]
        self.assertEqual(alias.get_string("name"), "com.example.game.Alias")
        self.assertEqual(alias.get_string("targetActivity"), "com.example.game.MainActivity")

        service = [c for c in app.children if isinstance(c, XmlElement) and c.name == "service"][0]
        self.assertEqual(service.get_string("name"), "com.example.game.Svc")
        self.assertEqual(service.get_string("process"), ":svc")
        self.assertEqual(service.get_string("permission"), new + ".permission.C2D")

        receiver = [c for c in app.children if isinstance(c, XmlElement) and c.name == "receiver"][0]
        self.assertEqual(receiver.get_string("name"), "com.example.game.BootReceiver")
        self.assertEqual(receiver.get_string("taskAffinity"), "")
        self.assertEqual(receiver.get_string("process"), "")

        provider = [c for c in app.children
                    if isinstance(c, XmlElement) and c.name == "provider"
                    and c.get_string("name") != BOOTSTRAP][0]
        self.assertEqual(provider.get_string("name"), "com.example.game.MyProvider")
        self.assertEqual(provider.get_string("authorities"),
                         new + ".provider;" + new + ".fileprovider;" + new + ".com.facebook.app.FacebookContentProvider123")
        self.assertEqual(provider.get_string("readPermission"), new + ".permission.C2D")
        self.assertEqual(provider.get_string("writePermission"), new + ".permission.OTHER")

        bootstrap = app.children[0]
        self.assertEqual(bootstrap.name, "provider")
        self.assertEqual(bootstrap.get_string("name"), BOOTSTRAP)
        self.assertEqual(bootstrap.get_string("authorities"), new + ".bootstrap")

        instrumentation = root.first("instrumentation")
        self.assertEqual(instrumentation.get_string("name"), "com.example.game.TestRunner")
        self.assertEqual(instrumentation.get_string("targetPackage"), new)

    def test_same_package_keeps_identifiers(self):
        doc = rename_document()
        before_perm = doc.root.find_all("permission")[0].get_string("name")
        report = patch_manifest(
            doc,
            new_package="com.example.game",
            provider_class=BOOTSTRAP,
            provider_authority="com.example.game.bootstrap",
        )
        self.assertFalse(report.package_renamed)
        self.assertEqual(report.renamed_permissions, 0)
        self.assertEqual(report.rewritten_components, 0)
        self.assertEqual(doc.root.first("application").get_string("name"), ".GameApp")
        self.assertEqual(doc.root.find_all("permission")[0].get_string("name"), before_perm)

    def test_missing_application_or_package_errors(self):
        root = element("manifest", [sattr("package", "com.example.x", namespace="")])
        with self.assertRaises(ValueError):
            patch_manifest(XmlDocument(root), "com.example.y", BOOTSTRAP, "a.b")
        root2 = element("manifest", [element("application")])
        with self.assertRaises(ValueError):
            patch_manifest(XmlDocument(root2), "com.example.y", BOOTSTRAP, "a.b")


if __name__ == "__main__":
    unittest.main()

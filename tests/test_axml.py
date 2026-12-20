"""AXML parser/writer tests against a real aapt2-compiled manifest."""

from __future__ import annotations

import unittest

from _util import fixture_manifest_bytes

from axml import AxmlError, XmlAttr, XmlDocument, XmlElement, parse_axml, serialize_axml


def snapshot(doc: XmlDocument):
    """Semantic snapshot: element/attr tree without pool layout details."""

    def element_snapshot(element: XmlElement):
        attrs = []
        for attr in element.attributes:
            attrs.append((attr.namespace, attr.name, attr.as_string(), attr.value_type,
                          attr.value_data if attr.value_type != 3 else None))
        children = []
        for child in element.children:
            if isinstance(child, XmlElement):
                children.append(element_snapshot(child))
            else:
                children.append(("text", child))
        return (element.namespace, element.name, tuple(attrs), tuple(children))

    return element_snapshot(doc.root)


class AxmlTest(unittest.TestCase):
    def test_parse_real_manifest(self):
        doc = parse_axml(fixture_manifest_bytes())
        self.assertEqual(doc.root.name, "manifest")
        self.assertEqual(doc.root.get_string("package", namespace=""), "com.gamepresence")
        self.assertEqual(doc.root.get_string("versionName"), "0.4")
        self.assertEqual(doc.root.get_string("versionCode"), "4")

        app = doc.root.first("application")
        self.assertIsNotNone(app)
        self.assertEqual(app.get_string("name"), "com.gamepresence.App")
        self.assertEqual(app.get_string("extractNativeLibs"), "false")

        packages = [p.get_string("name") for p in doc.root.find_all("package")]
        self.assertEqual(packages, ["com.discord"])

        # Resource map must identify android:name and android:extractNativeLibs.
        self.assertEqual(doc.attr_res_ids.get("name"), 0x01010003)
        self.assertEqual(doc.attr_res_ids.get("extractNativeLibs"), 0x010104EA)

    def test_roundtrip_semantics(self):
        doc = parse_axml(fixture_manifest_bytes())
        before = snapshot(doc)
        blob = serialize_axml(doc)
        self.assertEqual(blob[:4], b"\x03\x00\x08\x00")

        reparsed = parse_axml(blob)
        self.assertEqual(snapshot(reparsed), before)
        self.assertEqual(reparsed.namespaces, doc.namespaces)
        # Second roundtrip is byte-identical.
        self.assertEqual(serialize_axml(reparsed), blob)

    def test_roundtrip_nested_and_typed_values(self):
        doc = parse_axml(fixture_manifest_bytes())
        root = doc.root
        root.namespaces = list(doc.namespaces)
        app = root.first("application")
        app.set_attr(XmlAttr("", "customInt", None, 0x10, 123, None))
        app.set_attr(XmlAttr("", "customBool", None, 0x12, 0xFFFFFFFF, None))
        provider = XmlElement("", "provider")
        provider.set_attr(XmlAttr("http://schemas.android.com/apk/res/android", "name", None, 3, 0, "dev.test.P"))
        provider.set_attr(XmlAttr("http://schemas.android.com/apk/res/android", "authorities", None, 3, 0, "a;b"))
        provider.children.append("some text")
        app.children.insert(0, provider)

        reparsed = parse_axml(serialize_axml(doc))
        self.assertEqual(snapshot(reparsed), snapshot(doc))
        self.assertEqual(reparsed.root.first("application").get_string("customInt", namespace=""), "123")
        self.assertEqual(reparsed.root.first("application").get_string("customBool", namespace=""), "true")

    def test_rejects_garbage(self):
        with self.assertRaises(AxmlError):
            parse_axml(b"")
        with self.assertRaises(AxmlError):
            parse_axml(b"not an axml file")
        with self.assertRaises(AxmlError):
            parse_axml(b"\x03\x00\x08\x00\xff\xff\xff\x7f")


if __name__ == "__main__":
    unittest.main()

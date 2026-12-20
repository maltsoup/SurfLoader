"""Android binary XML (AXML) parser and writer.

Pure-stdlib implementation used by the SurfLoader desktop patcher. It parses
``AndroidManifest.xml`` from an APK into a small DOM, lets callers edit it, and
serializes the DOM back into the exact chunk layout Android's package manager
expects.

Only the subset of AXML needed by manifests is implemented, but unknown chunk
types are skipped safely and unknown typed values are preserved verbatim.
"""

from __future__ import annotations

import struct
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple, Union

ANDROID_NS = "http://schemas.android.com/apk/res/android"
NO_INDEX = 0xFFFFFFFF

# Chunk types (frameworks/base/libs/androidfw/include/androidfw/ResourceTypes.h)
RES_STRING_POOL_TYPE = 0x0001
RES_XML_TYPE = 0x0003
RES_XML_START_NAMESPACE_TYPE = 0x0100
RES_XML_END_NAMESPACE_TYPE = 0x0101
RES_XML_START_ELEMENT_TYPE = 0x0102
RES_XML_END_ELEMENT_TYPE = 0x0103
RES_XML_CDATA_TYPE = 0x0104
RES_XML_RESOURCE_MAP_TYPE = 0x0180

UTF8_FLAG = 0x100

# Res_value data types
TYPE_NULL = 0x00
TYPE_REFERENCE = 0x01
TYPE_ATTRIBUTE = 0x02
TYPE_STRING = 0x03
TYPE_FLOAT = 0x04
TYPE_DIMENSION = 0x05
TYPE_FRACTION = 0x06
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11
TYPE_INT_BOOLEAN = 0x12

# Framework attribute resource IDs (android.R.attr.* on API 36 / Android 16).
ATTR_NAME = 0x01010003
ATTR_EXPORTED = 0x01010010
ATTR_AUTHORITIES = 0x01010018
ATTR_EXTRACT_NATIVE_LIBS = 0x010104EA

BUILTIN_ATTR_IDS: Dict[str, int] = {
    "name": ATTR_NAME,
    "exported": ATTR_EXPORTED,
    "authorities": ATTR_AUTHORITIES,
    "extractNativeLibs": ATTR_EXTRACT_NATIVE_LIBS,
}


class AxmlError(Exception):
    """Raised when binary XML is malformed or cannot be serialized."""


@dataclass
class XmlAttr:
    namespace: str
    name: str
    raw_value: Optional[str]
    value_type: int
    value_data: int
    value_string: Optional[str] = None

    def as_string(self) -> Optional[str]:
        """Best-effort string view of the attribute value."""
        if self.value_type == TYPE_STRING:
            return self.value_string if self.value_string is not None else self.raw_value
        if self.value_type == TYPE_INT_BOOLEAN:
            return "true" if self.value_data != 0 else "false"
        if self.value_type in (TYPE_INT_DEC, TYPE_INT_HEX):
            return str(self.value_data)
        if self.raw_value is not None:
            return self.raw_value
        if self.value_type == TYPE_REFERENCE:
            return "@0x%08x" % self.value_data
        return None

    def set_string(self, value: str) -> None:
        self.value_type = TYPE_STRING
        self.value_string = value
        self.raw_value = None
        self.value_data = 0

    def set_boolean(self, value: bool) -> None:
        self.value_type = TYPE_INT_BOOLEAN
        self.value_string = None
        self.raw_value = None
        self.value_data = 0xFFFFFFFF if value else 0


@dataclass
class XmlElement:
    namespace: str
    name: str
    attributes: List[XmlAttr] = field(default_factory=list)
    children: List[Union["XmlElement", str]] = field(default_factory=list)

    def elements(self, tag: Optional[str] = None):
        for child in self.children:
            if isinstance(child, XmlElement):
                if tag is None or child.name == tag:
                    yield child

    def iter(self, tag: Optional[str] = None):
        yield self
        for child in self.children:
            if isinstance(child, XmlElement):
                yield from child.iter(tag)
        # tag filter applied by caller through find_all

    def find_all(self, tag: str) -> List["XmlElement"]:
        found: List[XmlElement] = []
        if self.name == tag:
            found.append(self)
        for child in self.children:
            if isinstance(child, XmlElement):
                found.extend(child.find_all(tag))
        return found

    def first(self, tag: str) -> Optional["XmlElement"]:
        matches = self.find_all(tag)
        return matches[0] if matches else None

    def get_attr(self, name: str, namespace: str = ANDROID_NS) -> Optional[XmlAttr]:
        for attr in self.attributes:
            if attr.name == name and attr.namespace == namespace:
                return attr
        return None

    def get_string(self, name: str, namespace: str = ANDROID_NS) -> Optional[str]:
        attr = self.get_attr(name, namespace)
        return attr.as_string() if attr is not None else None

    def set_attr(self, attr: XmlAttr) -> None:
        for index, existing in enumerate(self.attributes):
            if existing.name == attr.name and existing.namespace == attr.namespace:
                self.attributes[index] = attr
                return
        self.attributes.append(attr)


@dataclass
class XmlDocument:
    root: XmlElement
    namespaces: List[Tuple[str, str]] = field(default_factory=list)  # (prefix, uri)
    attr_res_ids: Dict[str, int] = field(default_factory=dict)
    utf8: bool = True


# ---------------------------------------------------------------------------
# Parsing
# ---------------------------------------------------------------------------


def _read_length8(data: bytes, pos: int) -> Tuple[int, int]:
    value = data[pos]
    pos += 1
    if value & 0x80:
        value = ((value & 0x7F) << 8) | data[pos]
        pos += 1
    return value, pos


def _read_length16(data: bytes, pos: int) -> Tuple[int, int]:
    value = struct.unpack_from("<H", data, pos)[0]
    pos += 2
    if value & 0x8000:
        low = struct.unpack_from("<H", data, pos)[0]
        pos += 2
        value = ((value & 0x7FFF) << 16) | low
    return value, pos


def _parse_string_pool(data: bytes, pos: int, header_size: int, chunk_size: int) -> Tuple[List[str], bool]:
    if header_size < 28:
        raise AxmlError("string pool header too small")
    string_count, style_count, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", data, pos + 8)
    end = pos + chunk_size
    offsets_pos = pos + header_size
    if offsets_pos + string_count * 4 > end:
        raise AxmlError("string pool offsets overflow chunk")
    offsets = struct.unpack_from("<%dI" % string_count, data, offsets_pos) if string_count else ()
    # Skip style offsets (not used by AXML manifests).
    base = pos + strings_start
    utf8 = bool(flags & UTF8_FLAG)
    strings: List[str] = []
    for offset in offsets:
        cursor = base + offset
        if cursor < pos or cursor >= end:
            raise AxmlError("string offset outside string pool")
        if utf8:
            _utf16_len, cursor = _read_length8(data, cursor)
            byte_len, cursor = _read_length8(data, cursor)
            raw = data[cursor:cursor + byte_len]
            if len(raw) != byte_len:
                raise AxmlError("truncated UTF-8 string")
            strings.append(raw.decode("utf-8", errors="replace"))
        else:
            char_len, cursor = _read_length16(data, cursor)
            raw = data[cursor:cursor + char_len * 2]
            if len(raw) != char_len * 2:
                raise AxmlError("truncated UTF-16 string")
            strings.append(raw.decode("utf-16-le", errors="replace"))
    return strings, utf8


def _parse_typed_value(data: bytes, pos: int) -> Tuple[int, int]:
    _size, _res0, value_type, value_data = struct.unpack_from("<HBBI", data, pos)
    return value_type, value_data


def parse_axml(data: bytes) -> XmlDocument:
    if len(data) < 8:
        raise AxmlError("file too short to be AXML")
    chunk_type, header_size, total_size = struct.unpack_from("<HHI", data, 0)
    if chunk_type != RES_XML_TYPE:
        raise AxmlError("not binary XML (chunk type 0x%04x)" % chunk_type)
    if header_size < 8 or total_size > len(data):
        raise AxmlError("invalid XML chunk header")
    end = total_size

    strings: Optional[List[str]] = None
    res_ids: List[int] = []
    namespaces: List[Tuple[str, str]] = []
    root: Optional[XmlElement] = None
    stack: List[XmlElement] = []

    def string_at(index: int, what: str) -> str:
        if strings is None:
            raise AxmlError("string reference before string pool")
        if index == NO_INDEX:
            return ""
        if index < 0 or index >= len(strings):
            raise AxmlError("%s string index %d out of range" % (what, index))
        return strings[index]

    pos = header_size
    while pos + 8 <= end:
        ctype, hsize, csize = struct.unpack_from("<HHI", data, pos)
        if csize < 8 or hsize > csize or pos + csize > end:
            raise AxmlError("invalid chunk at 0x%x (type 0x%04x, size %d)" % (pos, ctype, csize))

        if ctype == RES_STRING_POOL_TYPE:
            strings, _utf8 = _parse_string_pool(data, pos, hsize, csize)
        elif ctype == RES_XML_RESOURCE_MAP_TYPE:
            count = (csize - hsize) // 4
            res_ids = list(struct.unpack_from("<%dI" % count, data, pos + hsize)) if count else []
        elif ctype == RES_XML_START_NAMESPACE_TYPE:
            if hsize < 16 or csize < 24:
                raise AxmlError("invalid start namespace chunk")
            prefix_idx, uri_idx = struct.unpack_from("<II", data, pos + 16)
            prefix = string_at(prefix_idx, "namespace prefix")
            uri = string_at(uri_idx, "namespace uri")
            if (prefix, uri) not in namespaces:
                namespaces.append((prefix, uri))
        elif ctype == RES_XML_END_NAMESPACE_TYPE:
            pass
        elif ctype == RES_XML_START_ELEMENT_TYPE:
            if hsize < 16 or csize < hsize + 20:
                raise AxmlError("invalid start element chunk")
            ns_idx, name_idx = struct.unpack_from("<II", data, pos + 16)
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", data, pos + 24)
            if attr_size < 20:
                raise AxmlError("attribute size %d too small" % attr_size)
            attrs_pos = pos + 16 + attr_start
            if attrs_pos + attr_count * attr_size > pos + csize:
                raise AxmlError("attributes overflow start element chunk")
            element = XmlElement(string_at(ns_idx, "element namespace"), string_at(name_idx, "element name"))
            for i in range(attr_count):
                ap = attrs_pos + i * attr_size
                a_ns_idx, a_name_idx, a_raw_idx = struct.unpack_from("<III", data, ap)
                value_type, value_data = _parse_typed_value(data, ap + 12)
                raw_value = None
                if a_raw_idx != NO_INDEX and strings is not None and a_raw_idx < len(strings):
                    raw_value = strings[a_raw_idx]
                value_string = None
                if value_type == TYPE_STRING:
                    value_string = string_at(value_data, "attribute value")
                    if raw_value is None:
                        raw_value = value_string
                element.attributes.append(
                    XmlAttr(
                        namespace=string_at(a_ns_idx, "attribute namespace") if a_ns_idx != NO_INDEX else "",
                        name=string_at(a_name_idx, "attribute name"),
                        raw_value=raw_value,
                        value_type=value_type,
                        value_data=value_data if value_type != TYPE_STRING else 0,
                        value_string=value_string,
                    )
                )
            if stack:
                stack[-1].children.append(element)
            elif root is None:
                root = element
            else:
                raise AxmlError("multiple root elements")
            stack.append(element)
        elif ctype == RES_XML_END_ELEMENT_TYPE:
            if hsize < 16 or csize < 24:
                raise AxmlError("invalid end element chunk")
            if not stack:
                raise AxmlError("unbalanced end element")
            stack.pop()
        elif ctype == RES_XML_CDATA_TYPE:
            if hsize < 16 or csize < hsize + 12:
                raise AxmlError("invalid CDATA chunk")
            (data_idx,) = struct.unpack_from("<I", data, pos + 16)
            text = string_at(data_idx, "CDATA") if data_idx != NO_INDEX else ""
            if stack:
                stack[-1].children.append(text)
        # Unknown chunks are skipped.
        pos += csize

    if root is None:
        raise AxmlError("no root element in AXML")
    if stack:
        raise AxmlError("unclosed elements in AXML")

    strings = strings or []
    attr_res_ids: Dict[str, int] = {}
    for idx, res_id in enumerate(res_ids):
        if idx < len(strings) and res_id != 0:
            attr_res_ids[strings[idx]] = res_id

    return XmlDocument(root=root, namespaces=namespaces, attr_res_ids=attr_res_ids, utf8=True)


# ---------------------------------------------------------------------------
# Serialization
# ---------------------------------------------------------------------------


def _encode_length8(value: int) -> bytes:
    if value > 0x7FFF:
        raise AxmlError("string too long for UTF-8 pool length prefix")
    if value < 0x80:
        return bytes([value])
    return bytes([0x80 | ((value >> 8) & 0x7F), value & 0xFF])


def _encode_length16(value: int) -> bytes:
    if value > 0x7FFFFFFF:
        raise AxmlError("string too long for UTF-16 pool length prefix")
    if value < 0x8000:
        return struct.pack("<H", value)
    return struct.pack("<HH", 0x8000 | ((value >> 16) & 0x7FFF), value & 0xFFFF)


class _StringPool:
    def __init__(self) -> None:
        self.strings: List[str] = []
        self._indices: Dict[str, int] = {}

    def intern(self, value: str) -> int:
        existing = self._indices.get(value)
        if existing is not None:
            return existing
        index = len(self.strings)
        self.strings.append(value)
        self._indices[value] = index
        return index


def _used_attribute_names(root: XmlElement) -> List[str]:
    seen: List[str] = []
    seen_set = set()

    def visit(element: XmlElement) -> None:
        for attr in element.attributes:
            if attr.name not in seen_set:
                seen_set.add(attr.name)
                seen.append(attr.name)
        for child in element.children:
            if isinstance(child, XmlElement):
                visit(child)

    visit(root)
    return seen


def _build_string_pool_data(pool: _StringPool) -> bytes:
    blob = bytearray()
    offsets: List[int] = []
    for text in pool.strings:
        offsets.append(len(blob))
        encoded = text.encode("utf-8")
        utf16_len = len(text.encode("utf-16-le")) // 2
        blob += _encode_length8(utf16_len)
        blob += _encode_length8(len(encoded))
        blob += encoded
        blob += b"\x00"
    while len(blob) % 4:
        blob += b"\x00"

    string_count = len(pool.strings)
    header_size = 28
    strings_start = header_size + string_count * 4
    chunk_size = strings_start + len(blob)
    header = struct.pack(
        "<HHIIIIII",
        RES_STRING_POOL_TYPE,
        header_size,
        chunk_size,
        string_count,
        0,  # styleCount
        UTF8_FLAG,
        strings_start,
        0,  # stylesStart
    )
    return header + struct.pack("<%dI" % string_count, *offsets) + bytes(blob)


def serialize_axml(doc: XmlDocument) -> bytes:
    attr_ids: Dict[str, int] = dict(doc.attr_res_ids)
    for name, res_id in BUILTIN_ATTR_IDS.items():
        attr_ids.setdefault(name, res_id)

    used_names = _used_attribute_names(doc.root)
    remapped = sorted(((attr_ids[n], n) for n in used_names if n in attr_ids), key=lambda item: (item[0], item[1]))

    pool = _StringPool()
    res_ids: List[int] = []
    for res_id, name in remapped:
        pool.intern(name)
        res_ids.append(res_id)

    # Namespace declarations: every namespace referenced by the tree must have
    # a matching START_NAMESPACE chunk for tools/parsers that expect one.
    namespaces: List[Tuple[str, str]] = list(doc.namespaces)
    declared_uris = {uri for _prefix, uri in namespaces}

    def collect_namespace(uri: str) -> None:
        if not uri or uri in declared_uris:
            return
        prefix = "android" if uri == ANDROID_NS else "ns%d" % len(namespaces)
        namespaces.append((prefix, uri))
        declared_uris.add(uri)

    def visit_namespaces(element: XmlElement) -> None:
        collect_namespace(element.namespace)
        for attr in element.attributes:
            collect_namespace(attr.namespace)
        for child in element.children:
            if isinstance(child, XmlElement):
                visit_namespaces(child)

    visit_namespaces(doc.root)

    # Pre-intern namespace strings before the tree; order is otherwise cosmetic.
    for prefix, uri in namespaces:
        pool.intern(prefix)
        pool.intern(uri)

    def intern_attr(attr: XmlAttr) -> Tuple[int, int, int, int, int, int]:
        """Returns (ns_idx, name_idx, raw_idx, value_type, value_data)."""
        ns_idx = pool.intern(attr.namespace) if attr.namespace else NO_INDEX
        name_idx = pool.intern(attr.name)
        if attr.value_type == TYPE_STRING:
            value = attr.value_string if attr.value_string is not None else (attr.raw_value or "")
            value_idx = pool.intern(value)
            return ns_idx, name_idx, value_idx, TYPE_STRING, value_idx
        raw_idx = pool.intern(attr.raw_value) if attr.raw_value is not None else NO_INDEX
        return ns_idx, name_idx, raw_idx, attr.value_type, attr.value_data

    def emit_node(element: XmlElement, out: bytearray) -> None:
        attr_rows = [intern_attr(attr) for attr in element.attributes]
        ns_idx = pool.intern(element.namespace) if element.namespace else NO_INDEX
        name_idx = pool.intern(element.name)

        size = 36 + 20 * len(attr_rows)
        out += struct.pack("<HHIII", RES_XML_START_ELEMENT_TYPE, 16, size, 1, NO_INDEX)
        out += struct.pack(
            "<IIHHHHHH",
            ns_idx,
            name_idx,
            20,  # attributeStart, relative to the attrExt struct
            20,  # attributeSize
            len(attr_rows),
            0,  # idIndex
            0,  # classIndex
            0,  # styleIndex
        )
        for a_ns, a_name, a_raw, a_type, a_data in attr_rows:
            out += struct.pack("<IIIHBBI", a_ns, a_name, a_raw, 8, 0, a_type, a_data)

        for child in element.children:
            if isinstance(child, str):
                text_idx = pool.intern(child)
                out += struct.pack("<HHIIII", RES_XML_CDATA_TYPE, 16, 28, 1, NO_INDEX, text_idx)
                out += struct.pack("<HBBI", 8, 0, TYPE_STRING, text_idx)
            else:
                emit_node(child, out)

        out += struct.pack(
            "<HHIIIII",
            RES_XML_END_ELEMENT_TYPE,
            16,
            24,
            1,
            NO_INDEX,
            ns_idx,
            name_idx,
        )

    # Emit events first while interning strings (pool content is finalized
    # before the string pool chunk is written).
    events = bytearray()
    for prefix, uri in namespaces:
        prefix_idx = pool.intern(prefix)
        uri_idx = pool.intern(uri)
        events += struct.pack("<HHIIIII", RES_XML_START_NAMESPACE_TYPE, 16, 24, 1, NO_INDEX, prefix_idx, uri_idx)
    emit_node(doc.root, events)
    for prefix, uri in reversed(namespaces):
        prefix_idx = pool.intern(prefix)
        uri_idx = pool.intern(uri)
        events += struct.pack("<HHIIIII", RES_XML_END_NAMESPACE_TYPE, 16, 24, 1, NO_INDEX, prefix_idx, uri_idx)

    pool_chunk = _build_string_pool_data(pool)
    resmap_chunk = struct.pack("<HHI", RES_XML_RESOURCE_MAP_TYPE, 8, 8 + 4 * len(res_ids))
    if res_ids:
        resmap_chunk += struct.pack("<%dI" % len(res_ids), *res_ids)

    total_size = 8 + len(pool_chunk) + len(resmap_chunk) + len(events)
    header = struct.pack("<HHI", RES_XML_TYPE, 8, total_size)
    return header + pool_chunk + resmap_chunk + bytes(events)

package dev.surfloader.manager.patcher;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android binary XML (AXML) parser and writer, mirroring patcher/axml.py.
 *
 * <p>Pure Java (no Android framework types) so it can be unit-tested on a host
 * JVM and reused by the on-device patcher.
 */
public final class Axml {
    public static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int NO_INDEX = 0xFFFFFFFF;

    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_XML_START_NAMESPACE_TYPE = 0x0100;
    private static final int RES_XML_END_NAMESPACE_TYPE = 0x0101;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int RES_XML_END_ELEMENT_TYPE = 0x0103;
    private static final int RES_XML_CDATA_TYPE = 0x0104;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;
    private static final int UTF8_FLAG = 0x100;

    public static final int TYPE_STRING = 0x03;
    public static final int TYPE_INT_DEC = 0x10;
    public static final int TYPE_INT_HEX = 0x11;
    public static final int TYPE_INT_BOOLEAN = 0x12;

    // Framework attribute resource IDs (android.R.attr.*).
    public static final int ATTR_NAME = 0x01010003;
    public static final int ATTR_EXPORTED = 0x01010010;
    public static final int ATTR_AUTHORITIES = 0x01010018;
    public static final int ATTR_EXTRACT_NATIVE_LIBS = 0x010104EA;

    private static final Map<String, Integer> BUILTIN_ATTR_IDS = new LinkedHashMap<>();

    static {
        BUILTIN_ATTR_IDS.put("name", ATTR_NAME);
        BUILTIN_ATTR_IDS.put("exported", ATTR_EXPORTED);
        BUILTIN_ATTR_IDS.put("authorities", ATTR_AUTHORITIES);
        BUILTIN_ATTR_IDS.put("extractNativeLibs", ATTR_EXTRACT_NATIVE_LIBS);
    }

    private Axml() {
    }

    public static final class Attr {
        public final String namespace;
        public final String name;
        public String rawValue;
        public int valueType;
        public int valueData;
        public String valueString;

        public Attr(String namespace, String name, String rawValue, int valueType, int valueData, String valueString) {
            this.namespace = namespace == null ? "" : namespace;
            this.name = name;
            this.rawValue = rawValue;
            this.valueType = valueType;
            this.valueData = valueData;
            this.valueString = valueString;
        }

        public static Attr string(String name, String value) {
            return new Attr(ANDROID_NS, name, null, TYPE_STRING, 0, value);
        }

        public static Attr bool(String name, boolean value) {
            return new Attr(ANDROID_NS, name, null, TYPE_INT_BOOLEAN, value ? 0xFFFFFFFF : 0, null);
        }

        public String asString() {
            if (valueType == TYPE_STRING) {
                return valueString != null ? valueString : rawValue;
            }
            if (valueType == TYPE_INT_BOOLEAN) {
                return valueData != 0 ? "true" : "false";
            }
            if (valueType == TYPE_INT_DEC || valueType == TYPE_INT_HEX) {
                return Integer.toString(valueData);
            }
            if (rawValue != null) {
                return rawValue;
            }
            if (valueString != null) {
                return valueString;
            }
            if (valueType == 0x01) {
                return String.format("@0x%08x", valueData);
            }
            return null;
        }

        public void setString(String value) {
            valueType = TYPE_STRING;
            valueString = value;
            rawValue = null;
            valueData = 0;
        }

        public void setBoolean(boolean value) {
            valueType = TYPE_INT_BOOLEAN;
            valueString = null;
            rawValue = null;
            valueData = value ? 0xFFFFFFFF : 0;
        }
    }

    public static final class Element {
        public final String namespace;
        public final String name;
        public final List<Attr> attributes = new ArrayList<>();
        /** Children are either {@link Element} or {@link String} (CDATA). */
        public final List<Object> children = new ArrayList<>();

        public Element(String namespace, String name) {
            this.namespace = namespace == null ? "" : namespace;
            this.name = name;
        }

        public Attr getAttr(String name) {
            return getAttr(name, ANDROID_NS);
        }

        public Attr getAttr(String name, String namespace) {
            for (Attr attr : attributes) {
                if (attr.name.equals(name) && attr.namespace.equals(namespace == null ? "" : namespace)) {
                    return attr;
                }
            }
            return null;
        }

        public String getString(String name) {
            return getString(name, ANDROID_NS);
        }

        public String getString(String name, String namespace) {
            Attr attr = getAttr(name, namespace);
            return attr != null ? attr.asString() : null;
        }

        public void setAttr(Attr attr) {
            for (int i = 0; i < attributes.size(); i++) {
                Attr existing = attributes.get(i);
                if (existing.name.equals(attr.name) && existing.namespace.equals(attr.namespace)) {
                    attributes.set(i, attr);
                    return;
                }
            }
            attributes.add(attr);
        }

        public List<Element> findChildren(String tag) {
            List<Element> out = new ArrayList<>();
            for (Object child : children) {
                if (child instanceof Element && ((Element) child).name.equals(tag)) {
                    out.add((Element) child);
                }
            }
            return out;
        }

        public List<Element> findAll(String tag) {
            List<Element> out = new ArrayList<>();
            collectAll(this, tag, out);
            return out;
        }

        private static void collectAll(Element element, String tag, List<Element> out) {
            if (tag == null || element.name.equals(tag)) {
                out.add(element);
            }
            for (Object child : element.children) {
                if (child instanceof Element) {
                    collectAll((Element) child, tag, out);
                }
            }
        }

        public Element first(String tag) {
            List<Element> matches = findAll(tag);
            return matches.isEmpty() ? null : matches.get(0);
        }
    }

    public static final class Document {
        public final Element root;
        /** Namespace declarations as {prefix, uri}. */
        public final List<String[]> namespaces = new ArrayList<>();
        public final Map<String, Integer> attrResIds = new LinkedHashMap<>();

        public Document(Element root) {
            this.root = root;
        }
    }

    // -----------------------------------------------------------------------
    // Parsing
    // -----------------------------------------------------------------------

    public static Document parse(byte[] data) throws PatchException {
        if (data == null || data.length < 8) {
            throw new PatchException("file too short to be AXML");
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int chunkType = buf.getShort(0) & 0xFFFF;
        int headerSize = buf.getShort(2) & 0xFFFF;
        int totalSize = buf.getInt(4);
        if (chunkType != RES_XML_TYPE) {
            throw new PatchException(String.format("not binary XML (chunk type 0x%04x)", chunkType));
        }
        if (headerSize < 8 || totalSize > data.length || totalSize < 8) {
            throw new PatchException("invalid XML chunk header");
        }

        String[] strings = null;
        int[] resIds = new int[0];
        List<String[]> namespaces = new ArrayList<>();
        Element root = null;
        List<Element> stack = new ArrayList<>();

        int pos = headerSize;
        int end = totalSize;
        while (pos + 8 <= end) {
            int ctype = buf.getShort(pos) & 0xFFFF;
            int hsize = buf.getShort(pos + 2) & 0xFFFF;
            int csize = buf.getInt(pos + 4);
            if (csize < 8 || hsize > csize || pos + csize > end) {
                throw new PatchException(String.format("invalid chunk at 0x%x (type 0x%04x, size %d)", pos, ctype, csize));
            }

            switch (ctype) {
                case RES_STRING_POOL_TYPE: {
                    StringPoolResult pool = parseStringPool(buf, pos, hsize, csize);
                    strings = pool.strings;
                    break;
                }
                case RES_XML_RESOURCE_MAP_TYPE: {
                    int count = (csize - hsize) / 4;
                    resIds = new int[count];
                    for (int i = 0; i < count; i++) {
                        resIds[i] = buf.getInt(pos + hsize + i * 4);
                    }
                    break;
                }
                case RES_XML_START_NAMESPACE_TYPE: {
                    if (hsize < 16 || csize < 24) {
                        throw new PatchException("invalid start namespace chunk");
                    }
                    int prefixIdx = buf.getInt(pos + 16);
                    int uriIdx = buf.getInt(pos + 20);
                    String prefix = stringAt(strings, prefixIdx, "namespace prefix");
                    String uri = stringAt(strings, uriIdx, "namespace uri");
                    boolean seen = false;
                    for (String[] ns : namespaces) {
                        if (ns[0].equals(prefix) && ns[1].equals(uri)) {
                            seen = true;
                            break;
                        }
                    }
                    if (!seen) {
                        namespaces.add(new String[]{prefix, uri});
                    }
                    break;
                }
                case RES_XML_END_NAMESPACE_TYPE:
                    break;
                case RES_XML_START_ELEMENT_TYPE: {
                    if (hsize < 16 || csize < hsize + 20) {
                        throw new PatchException("invalid start element chunk");
                    }
                    int nsIdx = buf.getInt(pos + 16);
                    int nameIdx = buf.getInt(pos + 20);
                    int attrStart = buf.getShort(pos + 24) & 0xFFFF;
                    int attrSize = buf.getShort(pos + 26) & 0xFFFF;
                    int attrCount = buf.getShort(pos + 28) & 0xFFFF;
                    if (attrSize < 20) {
                        throw new PatchException("attribute size " + attrSize + " too small");
                    }
                    int attrsPos = pos + 16 + attrStart;
                    if ((long) attrsPos + (long) attrCount * attrSize > pos + csize) {
                        throw new PatchException("attributes overflow start element chunk");
                    }
                    Element element = new Element(
                            stringAt(strings, nsIdx, "element namespace"),
                            stringAt(strings, nameIdx, "element name"));
                    for (int i = 0; i < attrCount; i++) {
                        int ap = attrsPos + i * attrSize;
                        int aNsIdx = buf.getInt(ap);
                        int aNameIdx = buf.getInt(ap + 4);
                        int aRawIdx = buf.getInt(ap + 8);
                        // typedValue layout at ap+12: size(u16), res0(u8), dataType(u8), data(u32)
                        int valueType = data[ap + 15] & 0xFF;
                        int valueData = buf.getInt(ap + 16);
                        String rawValue = null;
                        if (aRawIdx != NO_INDEX && strings != null && aRawIdx >= 0 && aRawIdx < strings.length) {
                            rawValue = strings[aRawIdx];
                        }
                        String valueString = null;
                        if (valueType == TYPE_STRING) {
                            valueString = stringAt(strings, valueData, "attribute value");
                            if (rawValue == null) {
                                rawValue = valueString;
                            }
                            valueData = 0;
                        }
                        element.attributes.add(new Attr(
                                aNsIdx == NO_INDEX ? "" : stringAt(strings, aNsIdx, "attribute namespace"),
                                stringAt(strings, aNameIdx, "attribute name"),
                                rawValue,
                                valueType,
                                valueData,
                                valueString));
                    }
                    if (!stack.isEmpty()) {
                        stack.get(stack.size() - 1).children.add(element);
                    } else if (root == null) {
                        root = element;
                    } else {
                        throw new PatchException("multiple root elements");
                    }
                    stack.add(element);
                    break;
                }
                case RES_XML_END_ELEMENT_TYPE: {
                    if (hsize < 16 || csize < 24) {
                        throw new PatchException("invalid end element chunk");
                    }
                    if (stack.isEmpty()) {
                        throw new PatchException("unbalanced end element");
                    }
                    stack.remove(stack.size() - 1);
                    break;
                }
                case RES_XML_CDATA_TYPE: {
                    if (hsize < 16 || csize < hsize + 12) {
                        throw new PatchException("invalid CDATA chunk");
                    }
                    int dataIdx = buf.getInt(pos + 16);
                    String text = dataIdx == NO_INDEX ? "" : stringAt(strings, dataIdx, "CDATA");
                    if (!stack.isEmpty()) {
                        stack.get(stack.size() - 1).children.add(text);
                    }
                    break;
                }
                default:
                    break; // skip unknown chunks
            }
            pos += csize;
        }

        if (root == null) {
            throw new PatchException("no root element in AXML");
        }
        if (!stack.isEmpty()) {
            throw new PatchException("unclosed elements in AXML");
        }

        Document doc = new Document(root);
        doc.namespaces.addAll(namespaces);
        if (strings != null) {
            for (int i = 0; i < resIds.length && i < strings.length; i++) {
                if (resIds[i] != 0 && strings[i] != null) {
                    doc.attrResIds.put(strings[i], resIds[i]);
                }
            }
        }
        return doc;
    }

    private static final class StringPoolResult {
        final String[] strings;

        StringPoolResult(String[] strings) {
            this.strings = strings;
        }
    }

    private static StringPoolResult parseStringPool(ByteBuffer buf, int pos, int headerSize, int chunkSize)
            throws PatchException {
        if (headerSize < 28) {
            throw new PatchException("string pool header too small");
        }
        int stringCount = buf.getInt(pos + 8);
        int flags = buf.getInt(pos + 16);
        int stringsStart = buf.getInt(pos + 20);
        int offsetsPos = pos + headerSize;
        int end = pos + chunkSize;
        if (stringCount < 0 || offsetsPos + (long) stringCount * 4 > end) {
            throw new PatchException("string pool offsets overflow chunk");
        }
        int base = pos + stringsStart;
        boolean utf8 = (flags & UTF8_FLAG) != 0;
        String[] strings = new String[stringCount];
        for (int i = 0; i < stringCount; i++) {
            int cursor = base + buf.getInt(offsetsPos + i * 4);
            if (cursor < pos || cursor >= end) {
                throw new PatchException("string offset outside string pool");
            }
            if (utf8) {
                cursor = skipLength8(buf, cursor);
                int[] res = readLength8(buf, cursor);
                int byteLen = res[0];
                cursor = res[1];
                if (byteLen < 0 || cursor + byteLen > end) {
                    throw new PatchException("truncated UTF-8 string");
                }
                byte[] raw = new byte[byteLen];
                for (int j = 0; j < byteLen; j++) {
                    raw[j] = buf.get(cursor + j);
                }
                strings[i] = new String(raw, StandardCharsets.UTF_8);
            } else {
                int[] res = readLength16(buf, cursor);
                int charLen = res[0];
                cursor = res[1];
                if (charLen < 0 || cursor + (long) charLen * 2 > end) {
                    throw new PatchException("truncated UTF-16 string");
                }
                byte[] raw = new byte[charLen * 2];
                for (int j = 0; j < raw.length; j++) {
                    raw[j] = buf.get(cursor + j);
                }
                strings[i] = new String(raw, StandardCharsets.UTF_16LE);
            }
        }
        return new StringPoolResult(strings);
    }

    private static int skipLength8(ByteBuffer buf, int pos) throws PatchException {
        return readLength8(buf, pos)[1];
    }

    private static int[] readLength8(ByteBuffer buf, int pos) throws PatchException {
        if (pos >= buf.limit()) throw new PatchException("truncated length");
        int value = buf.get(pos) & 0xFF;
        pos++;
        if ((value & 0x80) != 0) {
            if (pos >= buf.limit()) throw new PatchException("truncated length");
            value = ((value & 0x7F) << 8) | (buf.get(pos) & 0xFF);
            pos++;
        }
        return new int[]{value, pos};
    }

    private static int[] readLength16(ByteBuffer buf, int pos) throws PatchException {
        if (pos + 2 > buf.limit()) throw new PatchException("truncated length");
        int value = buf.getShort(pos) & 0xFFFF;
        pos += 2;
        if ((value & 0x8000) != 0) {
            if (pos + 2 > buf.limit()) throw new PatchException("truncated length");
            int low = buf.getShort(pos) & 0xFFFF;
            pos += 2;
            value = ((value & 0x7FFF) << 16) | low;
        }
        return new int[]{value, pos};
    }

    private static String stringAt(String[] strings, int index, String what) throws PatchException {
        if (index == NO_INDEX) {
            return "";
        }
        if (strings == null) {
            throw new PatchException("string reference before string pool");
        }
        if (index < 0 || index >= strings.length) {
            throw new PatchException(what + " string index " + index + " out of range");
        }
        return strings[index];
    }

    // -----------------------------------------------------------------------
    // Serialization
    // -----------------------------------------------------------------------

    private static final class Pool {
        final List<String> strings = new ArrayList<>();
        final Map<String, Integer> indices = new LinkedHashMap<>();

        int intern(String value) {
            Integer existing = indices.get(value);
            if (existing != null) {
                return existing;
            }
            int index = strings.size();
            strings.add(value);
            indices.put(value, index);
            return index;
        }
    }

    private static byte[] encodeLength8(int value) throws PatchException {
        if (value > 0x7FFF) {
            throw new PatchException("string too long for UTF-8 pool length prefix");
        }
        if (value < 0x80) {
            return new byte[]{(byte) value};
        }
        return new byte[]{(byte) (0x80 | ((value >> 8) & 0x7F)), (byte) (value & 0xFF)};
    }

    public static byte[] serialize(Document doc) throws PatchException {
        Map<String, Integer> attrIds = new LinkedHashMap<>(doc.attrResIds);
        for (Map.Entry<String, Integer> entry : BUILTIN_ATTR_IDS.entrySet()) {
            attrIds.putIfAbsent(entry.getKey(), entry.getValue());
        }

        // Remapped attribute names must occupy the first string indices.
        List<String> usedNames = new ArrayList<>();
        collectAttributeNames(doc.root, usedNames);
        List<Map.Entry<Integer, String>> remapped = new ArrayList<>();
        for (String name : usedNames) {
            Integer id = attrIds.get(name);
            if (id != null) {
                remapped.add(new java.util.AbstractMap.SimpleImmutableEntry<>(id, name));
            }
        }
        remapped.sort((a, b) -> {
            int cmp = Integer.compare(a.getKey(), b.getKey());
            return cmp != 0 ? cmp : a.getValue().compareTo(b.getValue());
        });

        Pool pool = new Pool();
        int[] resIds = new int[remapped.size()];
        for (int i = 0; i < remapped.size(); i++) {
            pool.intern(remapped.get(i).getValue());
            resIds[i] = remapped.get(i).getKey();
        }

        List<String[]> namespaces = new ArrayList<>(doc.namespaces);
        List<String> declaredUris = new ArrayList<>();
        for (String[] ns : namespaces) {
            declaredUris.add(ns[1]);
        }
        collectNamespaces(doc.root, namespaces, declaredUris);

        for (String[] ns : namespaces) {
            pool.intern(ns[0]);
            pool.intern(ns[1]);
        }

        ByteArrayOutputStream events = new ByteArrayOutputStream();
        for (String[] ns : namespaces) {
            int prefixIdx = pool.intern(ns[0]);
            int uriIdx = pool.intern(ns[1]);
            writeNamespaceChunk(events, RES_XML_START_NAMESPACE_TYPE, prefixIdx, uriIdx);
        }
        emitElement(doc.root, pool, events);
        for (int i = namespaces.size() - 1; i >= 0; i--) {
            String[] ns = namespaces.get(i);
            int prefixIdx = pool.intern(ns[0]);
            int uriIdx = pool.intern(ns[1]);
            writeNamespaceChunk(events, RES_XML_END_NAMESPACE_TYPE, prefixIdx, uriIdx);
        }

        byte[] poolChunk = buildStringPool(pool);
        ByteArrayOutputStream resmapChunk = new ByteArrayOutputStream();
        writeShort(resmapChunk, RES_XML_RESOURCE_MAP_TYPE);
        writeShort(resmapChunk, 8);
        writeInt(resmapChunk, 8 + 4 * resIds.length);
        for (int id : resIds) {
            writeInt(resmapChunk, id);
        }

        byte[] eventBytes = events.toByteArray();
        int totalSize = 8 + poolChunk.length + resmapChunk.size() + eventBytes.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(totalSize);
        writeShort(out, RES_XML_TYPE);
        writeShort(out, 8);
        writeInt(out, totalSize);
        out.write(poolChunk, 0, poolChunk.length);
        byte[] resBytes = resmapChunk.toByteArray();
        out.write(resBytes, 0, resBytes.length);
        out.write(eventBytes, 0, eventBytes.length);
        return out.toByteArray();
    }

    private static void collectAttributeNames(Element element, List<String> names) {
        for (Attr attr : element.attributes) {
            if (!names.contains(attr.name)) {
                names.add(attr.name);
            }
        }
        for (Object child : element.children) {
            if (child instanceof Element) {
                collectAttributeNames((Element) child, names);
            }
        }
    }

    private static void collectNamespaces(Element element, List<String[]> namespaces, List<String> declaredUris) {
        addNamespace(element.namespace, namespaces, declaredUris);
        for (Attr attr : element.attributes) {
            addNamespace(attr.namespace, namespaces, declaredUris);
        }
        for (Object child : element.children) {
            if (child instanceof Element) {
                collectNamespaces((Element) child, namespaces, declaredUris);
            }
        }
    }

    private static void addNamespace(String uri, List<String[]> namespaces, List<String> declaredUris) {
        if (uri == null || uri.isEmpty() || declaredUris.contains(uri)) {
            return;
        }
        String prefix = ANDROID_NS.equals(uri) ? "android" : "ns" + namespaces.size();
        namespaces.add(new String[]{prefix, uri});
        declaredUris.add(uri);
    }

    private static void writeNamespaceChunk(ByteArrayOutputStream out, int type, int prefixIdx, int uriIdx) {
        writeShort(out, type);
        writeShort(out, 16);
        writeInt(out, 24);
        writeInt(out, 1); // lineNumber
        writeInt(out, NO_INDEX); // comment
        writeInt(out, prefixIdx);
        writeInt(out, uriIdx);
    }

    private static void emitElement(Element element, Pool pool, ByteArrayOutputStream out) throws PatchException {
        int attrCount = element.attributes.size();
        int[] nsIdx = new int[attrCount];
        int[] nameIdx = new int[attrCount];
        int[] rawIdx = new int[attrCount];
        int[] valueTypes = new int[attrCount];
        int[] valueData = new int[attrCount];
        for (int i = 0; i < attrCount; i++) {
            Attr attr = element.attributes.get(i);
            nsIdx[i] = attr.namespace.isEmpty() ? NO_INDEX : pool.intern(attr.namespace);
            nameIdx[i] = pool.intern(attr.name);
            if (attr.valueType == TYPE_STRING) {
                String value = attr.valueString != null ? attr.valueString : (attr.rawValue != null ? attr.rawValue : "");
                int valueIdx = pool.intern(value);
                rawIdx[i] = valueIdx;
                valueTypes[i] = TYPE_STRING;
                valueData[i] = valueIdx;
            } else {
                rawIdx[i] = attr.rawValue != null ? pool.intern(attr.rawValue) : NO_INDEX;
                valueTypes[i] = attr.valueType;
                valueData[i] = attr.valueData;
            }
        }
        int elemNsIdx = element.namespace.isEmpty() ? NO_INDEX : pool.intern(element.namespace);
        int elemNameIdx = pool.intern(element.name);

        int size = 36 + 20 * attrCount;
        writeShort(out, RES_XML_START_ELEMENT_TYPE);
        writeShort(out, 16);
        writeInt(out, size);
        writeInt(out, 1);
        writeInt(out, NO_INDEX);
        writeInt(out, elemNsIdx);
        writeInt(out, elemNameIdx);
        writeShort(out, 20);
        writeShort(out, 20);
        writeShort(out, attrCount);
        writeShort(out, 0);
        writeShort(out, 0);
        writeShort(out, 0);
        for (int i = 0; i < attrCount; i++) {
            writeInt(out, nsIdx[i]);
            writeInt(out, nameIdx[i]);
            writeInt(out, rawIdx[i]);
            writeShort(out, 8);
            out.write(0);
            out.write(valueTypes[i]);
            writeInt(out, valueData[i]);
        }

        for (Object child : element.children) {
            if (child instanceof String) {
                int textIdx = pool.intern((String) child);
                writeShort(out, RES_XML_CDATA_TYPE);
                writeShort(out, 16);
                writeInt(out, 28);
                writeInt(out, 1);
                writeInt(out, NO_INDEX);
                writeInt(out, textIdx);
                writeShort(out, 8);
                out.write(0);
                out.write(TYPE_STRING);
                writeInt(out, textIdx);
            } else if (child instanceof Element) {
                emitElement((Element) child, pool, out);
            }
        }

        writeShort(out, RES_XML_END_ELEMENT_TYPE);
        writeShort(out, 16);
        writeInt(out, 24);
        writeInt(out, 1);
        writeInt(out, NO_INDEX);
        writeInt(out, elemNsIdx);
        writeInt(out, elemNameIdx);
    }

    private static byte[] buildStringPool(Pool pool) throws PatchException {
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        int[] offsets = new int[pool.strings.size()];
        for (int i = 0; i < pool.strings.size(); i++) {
            String text = pool.strings.get(i);
            offsets[i] = blob.size();
            byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
            int utf16Len = text.getBytes(StandardCharsets.UTF_16LE).length / 2;
            byte[] l1 = encodeLength8(utf16Len);
            byte[] l2 = encodeLength8(encoded.length);
            blob.write(l1, 0, l1.length);
            blob.write(l2, 0, l2.length);
            blob.write(encoded, 0, encoded.length);
            blob.write(0);
        }
        while (blob.size() % 4 != 0) {
            blob.write(0);
        }

        int stringCount = pool.strings.size();
        int headerSize = 28;
        int stringsStart = headerSize + stringCount * 4;
        int chunkSize = stringsStart + blob.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream(chunkSize);
        writeShort(out, RES_STRING_POOL_TYPE);
        writeShort(out, headerSize);
        writeInt(out, chunkSize);
        writeInt(out, stringCount);
        writeInt(out, 0); // styleCount
        writeInt(out, UTF8_FLAG);
        writeInt(out, stringsStart);
        writeInt(out, 0); // stylesStart
        for (int offset : offsets) {
            writeInt(out, offset);
        }
        byte[] blobBytes = blob.toByteArray();
        out.write(blobBytes, 0, blobBytes.length);
        return out.toByteArray();
    }

    static void writeShort(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    static void writeInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }
}

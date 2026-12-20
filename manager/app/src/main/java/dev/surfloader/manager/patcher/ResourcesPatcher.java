package dev.surfloader.manager.patcher;

import java.nio.charset.StandardCharsets;

/**
 * Patches the application package name embedded in {@code resources.arsc}.
 *
 * <p>Android's {@code Context.getPackageName()} returns the manifest package
 * name, while {@code Resources.getIdentifier(name, type, packageName)} resolves
 * the package inside the resource table. Unity's player calls
 * {@code getIdentifier(..., getPackageName())} during view creation and then
 * unconditionally looks up the returned ID, so a manifest-only package rename
 * crashes the game with {@code Resources$NotFoundException}.</p>
 */
public final class ResourcesPatcher {
    public static final String RESOURCES_ENTRY = "resources.arsc";
    public static final String ENVIRONMENT_BUILD_ENTRY = "assets/environments/environment_build.json";
    public static final String GOOGLE_SERVICES_DESKTOP_ENTRY = "assets/google-services-desktop.json";

    private static final int CHUNK_RES_TABLE = 0x0002;
    private static final int CHUNK_RES_TABLE_PACKAGE = 0x0200;
    private static final int PACKAGE_HEADER_SIZE = 288;
    private static final int PACKAGE_NAME_OFFSET = 12;
    private static final int PACKAGE_NAME_CHARS = 128;
    private static final int PACKAGE_NAME_BYTES = PACKAGE_NAME_CHARS * 2;

    private ResourcesPatcher() {
    }

    /**
     * Returns a copy of {@code arsc} whose matching package name is replaced
     * by {@code newPackage}. The name field is a fixed 128-char UTF-16LE array,
     * so the chunk size does not change; callers must still rewrite the ZIP
     * entry so its CRC is updated.
     */
    public static byte[] patchPackageName(byte[] arsc, String oldPackage, String newPackage) throws PatchException {
        if (arsc == null) {
            throw new PatchException("resources.arsc is missing");
        }
        if (oldPackage == null || oldPackage.isEmpty() || newPackage == null || newPackage.isEmpty()) {
            throw new PatchException("resources.arsc package name must not be empty");
        }
        if (newPackage.length() >= PACKAGE_NAME_CHARS) {
            throw new PatchException("package name is too long for resources.arsc: " + newPackage);
        }
        if (oldPackage.equals(newPackage)) {
            return arsc.clone();
        }
        if (arsc.length < 12) {
            throw new PatchException("resources.arsc is truncated");
        }
        int tableType = readU16(arsc, 0);
        int headerSize = readU16(arsc, 2);
        if (tableType != CHUNK_RES_TABLE) {
            throw new PatchException("resources.arsc has an invalid table header");
        }
        if (headerSize < 12 || headerSize > arsc.length) {
            throw new PatchException("resources.arsc has an invalid header size");
        }

        byte[] out = arsc.clone();
        byte[] replacement = new byte[PACKAGE_NAME_BYTES];
        byte[] encoded = newPackage.getBytes(StandardCharsets.UTF_16LE);
        System.arraycopy(encoded, 0, replacement, 0, encoded.length);

        int offset = headerSize;
        boolean patched = false;
        while (offset + 8 <= out.length) {
            int type = readU16(out, offset);
            int chunkHeaderSize = readU16(out, offset + 2);
            long chunkSize = readU32(out, offset + 4);
            if (chunkHeaderSize < 8 || chunkSize < chunkHeaderSize || offset + chunkSize > out.length) {
                throw new PatchException("resources.arsc contains a truncated or invalid chunk");
            }
            if (type == CHUNK_RES_TABLE_PACKAGE) {
                if (chunkSize < PACKAGE_HEADER_SIZE) {
                    throw new PatchException("resources.arsc package chunk is truncated");
                }
                String name = decodePackageName(out, offset + PACKAGE_NAME_OFFSET);
                if (oldPackage.equals(name)) {
                    System.arraycopy(replacement, 0, out, offset + PACKAGE_NAME_OFFSET, PACKAGE_NAME_BYTES);
                    patched = true;
                }
            }
            offset += (int) chunkSize;
        }
        if (!patched) {
            throw new PatchException("resources.arsc has no package named " + oldPackage);
        }
        return out;
    }

    /** Returns the first package name declared in the resource table, or null. */
    public static String readPackageName(byte[] arsc) {
        if (arsc == null || arsc.length < 12) {
            return null;
        }
        int headerSize = readU16(arsc, 2);
        if (readU16(arsc, 0) != CHUNK_RES_TABLE || headerSize < 12 || headerSize > arsc.length) {
            return null;
        }
        int offset = headerSize;
        while (offset + 8 <= arsc.length) {
            int type = readU16(arsc, offset);
            int chunkHeaderSize = readU16(arsc, offset + 2);
            long chunkSize = readU32(arsc, offset + 4);
            if (chunkHeaderSize < 8 || chunkSize < chunkHeaderSize || offset + chunkSize > arsc.length) {
                return null;
            }
            if (type == CHUNK_RES_TABLE_PACKAGE && chunkSize >= PACKAGE_HEADER_SIZE) {
                return decodePackageName(arsc, offset + PACKAGE_NAME_OFFSET);
            }
            offset += (int) chunkSize;
        }
        return null;
    }

    /** Updates package identifiers stored in packaged Unity/environment assets. */
    public static byte[] patchAsset(String entryName, byte[] data, String oldPackage, String newPackage)
            throws PatchException {
        if (data == null || oldPackage == null || newPackage == null || oldPackage.equals(newPackage)) {
            return data;
        }
        String text = new String(data, StandardCharsets.UTF_8);
        String patched = text;
        if (ENVIRONMENT_BUILD_ENTRY.equals(entryName)) {
            patched = replaceJsonString(text, "androidApplicationIdentifier", oldPackage, newPackage);
        } else if (GOOGLE_SERVICES_DESKTOP_ENTRY.equals(entryName)) {
            patched = replaceJsonString(text, "package_name", oldPackage, newPackage);
        }
        if (patched.equals(text)) {
            return data;
        }
        return patched.getBytes(StandardCharsets.UTF_8);
    }

    private static String replaceJsonString(String text, String key, String oldValue, String newValue) {
        // Preserve surrounding whitespace/formatting of the JSON asset.
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
                "(\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*\")"
                        + java.util.regex.Pattern.quote(oldValue) + "(\")");
        java.util.regex.Matcher matcher = pattern.matcher(text);
        StringBuffer out = new StringBuffer();
        boolean found = false;
        while (matcher.find()) {
            found = true;
            matcher.appendReplacement(out,
                    java.util.regex.Matcher.quoteReplacement(matcher.group(1) + newValue + matcher.group(2)));
        }
        if (!found) {
            return text;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String decodePackageName(byte[] data, int offset) {
        int charCount = 0;
        while (charCount < PACKAGE_NAME_CHARS) {
            int lo = data[offset + charCount * 2] & 0xFF;
            int hi = data[offset + charCount * 2 + 1] & 0xFF;
            if (lo == 0 && hi == 0) {
                break;
            }
            charCount++;
        }
        return new String(data, offset, charCount * 2, StandardCharsets.UTF_16LE);
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static long readU32(byte[] data, int offset) {
        return (readU16(data, offset)) | ((long) readU16(data, offset + 2) << 16);
    }
}

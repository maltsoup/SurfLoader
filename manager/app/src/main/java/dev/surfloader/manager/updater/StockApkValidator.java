package dev.surfloader.manager.updater;

import dev.surfloader.manager.patcher.Axml;
import dev.surfloader.manager.patcher.ManifestPatcher;
import dev.surfloader.manager.patcher.PatchException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Structural validation for stock Subway Surfers APKs. A valid stock APK must:
 * <ul>
 *   <li>be a readable zip with a binary AndroidManifest.xml,</li>
 *   <li>declares package {@code com.kiloo.subwaysurf},</li>
 *   <li>not already carry the SurfLoader bootstrap provider,</li>
 *   <li>contain {@code classes.dex}, arm64-v8a libraries and a Unity native
 *       library ({@code libunity.so} or {@code libil2cpp.so}).</li>
 * </ul>
 */
public final class StockApkValidator {
    private StockApkValidator() {
    }

    public static ManifestPatcher.ManifestInfo validate(File file) throws IOException, PatchException {
        if (file == null || !file.isFile()) {
            throw new PatchException("Stock APK not found.");
        }
        if (file.length() <= 0L) {
            throw new PatchException("Stock APK is empty.");
        }
        try (ZipFile zip = new ZipFile(file)) {
            ZipEntry manifestEntry = zip.getEntry("AndroidManifest.xml");
            if (manifestEntry == null) {
                throw new PatchException("Not an APK: AndroidManifest.xml is missing.");
            }
            byte[] rawManifest;
            try (InputStream in = zip.getInputStream(manifestEntry)) {
                rawManifest = readAll(in);
            }
            Axml.Document doc = Axml.parse(rawManifest);
            if (ManifestPatcher.hasBootstrapProvider(doc)) {
                throw new PatchException(
                        "This APK is already patched with SurfLoader. Import the stock APK instead.");
            }
            ManifestPatcher.ManifestInfo info = ManifestPatcher.describe(doc);
            if (!StockApkSource.PACKAGE_NAME.equals(info.packageName)) {
                throw new PatchException("This APK is '" + info.packageName
                        + "', not Subway Surfers (" + StockApkSource.PACKAGE_NAME + ").");
            }

            boolean hasDex = false;
            boolean hasArm64 = false;
            boolean hasUnity = false;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if ("classes.dex".equals(name)) {
                    hasDex = true;
                }
                if (name.startsWith("lib/arm64-v8a/")) {
                    hasArm64 = true;
                    if ("lib/arm64-v8a/libunity.so".equals(name)
                            || "lib/arm64-v8a/libil2cpp.so".equals(name)) {
                        hasUnity = true;
                    }
                }
            }
            if (!hasDex) {
                throw new PatchException("APK has no classes.dex.");
            }
            if (!hasArm64) {
                throw new PatchException(
                        "APK has no lib/arm64-v8a/ libraries. Import a universal or arm64-v8a base APK.");
            }
            if (!hasUnity) {
                throw new PatchException("No arm64 Unity libraries (libunity.so / libil2cpp.so) found. "
                        + "Import a universal or arm64-v8a base APK, not an ABI split.");
            }
            return info;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}

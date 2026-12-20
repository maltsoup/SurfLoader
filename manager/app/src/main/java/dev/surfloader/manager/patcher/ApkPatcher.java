package dev.surfloader.manager.patcher;

import com.android.zipflinger.BytesSource;
import com.android.zipflinger.ZipArchive;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Repacks a stock APK with the SurfLoader bootstrap dex, native loader,
 * embedded mods and a patched manifest. The output is ready to sign with
 * {@link ApkSignerUtil}.
 */
public final class ApkPatcher {
    public static final String EMBEDDED_LIB_DIR = "lib/arm64-v8a/";
    public static final String LOADER_LIB_NAME = "libsurfloader.so";
    public static final String EMBEDDED_MOD_PREFIX = "libslmod_";
    /** 16 KB LOAD alignment for uncompressed native libraries. */
    private static final long PAGE_ALIGNMENT_16K = 16384L;

    private static final Pattern DEX_PATTERN = Pattern.compile("^classes(\\d*)\\.dex$");

    private ApkPatcher() {
    }

    public interface ProgressListener {
        void onProgress(String message);
    }

    public static final class Result {
        public File unsignedApk;
        public File outputApk;
        public String stockPackage;
        public String packageName;
        public String dexEntry;
        public final List<String> embeddedMods = new ArrayList<>();
        public ManifestPatcher.Report manifestReport;
    }

    public static String defaultNewPackage(String stockPackage) {
        return stockPackage + ".surfloader";
    }

    public static Result patch(
            File stockApk,
            File outputApk,
            File loaderSo,
            File bootstrapDex,
            List<File> modFiles,
            String explicitNewPackage,
            boolean keepPackage,
            ProgressListener listener) throws IOException, PatchException {
        return patch(stockApk, outputApk, loaderSo, bootstrapDex, modFiles, explicitNewPackage, keepPackage, listener, null);
    }

    /**
     * Performs the unsigned repack. When {@code identity} is non-null the
     * result is also signed with v1/v2/v3 into {@code outputApk}; otherwise
     * {@code outputApk} receives the unsigned zipflinger archive.
     */
    public static Result patch(
            File stockApk,
            File outputApk,
            File loaderSo,
            File bootstrapDex,
            List<File> modFiles,
            String explicitNewPackage,
            boolean keepPackage,
            ProgressListener listener,
            SigningIdentity identity) throws IOException, PatchException {
        if (stockApk == null || !stockApk.isFile()) {
            throw new PatchException("stock APK not found");
        }
        if (loaderSo == null || !loaderSo.isFile()) {
            throw new PatchException("loader library not found");
        }
        if (bootstrapDex == null || !bootstrapDex.isFile()) {
            throw new PatchException("bootstrap dex not found");
        }
        validateArm64Elf(loaderSo.toPath());
        validateDex(bootstrapDex.toPath());

        List<File> mods = modFiles != null ? modFiles : Collections.emptyList();
        Map<String, File> modEntries = new LinkedHashMap<>();
        for (File mod : mods) {
            if (!mod.isFile()) {
                throw new PatchException("mod not found: " + mod);
            }
            validateArm64Elf(mod.toPath());
            String entry = embeddedModEntryName(mod.getName());
            if (modEntries.containsKey(entry)) {
                throw new PatchException("duplicate embedded mod name: " + entry);
            }
            modEntries.put(entry, mod);
        }

        Path outPath = outputApk.toPath().toAbsolutePath();
        if (outPath.getParent() == null || !Files.isDirectory(outPath.getParent())) {
            throw new PatchException("output directory does not exist: " + outPath.getParent());
        }
        if (stockApk.toPath().toAbsolutePath().equals(outPath)) {
            throw new PatchException("output APK must be different from stock APK");
        }

        notifyProgress(listener, "Copying stock APK");
        Path work = outPath.resolveSibling(".surfloader-work-" + System.nanoTime() + ".apk");
        Result result = new Result();
        result.unsignedApk = work.toFile();
        result.outputApk = outputApk;

        try {
            Map<String, com.android.zipflinger.Entry> stockEntries =
                    ZipArchive.listEntries(stockApk);
            List<String> names = new ArrayList<>(stockEntries.keySet());
            Set<String> nameSet = stockEntries.keySet();

            notifyProgress(listener, "Reading manifest");
            byte[] rawManifest;
            try (ZipArchive stockArchive = new ZipArchive(stockApk)) {
                ByteBuffer manifestBuf = stockArchive.getContent("AndroidManifest.xml");
                if (manifestBuf == null) {
                    throw new PatchException("input is not an APK (AndroidManifest.xml missing)");
                }
                rawManifest = new byte[manifestBuf.remaining()];
                manifestBuf.get(rawManifest);
            }
            if (!nameSet.contains("classes.dex")) {
                throw new PatchException("input APK has no classes.dex");
            }
            boolean hasArm64 = false;
            boolean alreadyPatched = false;
            for (String name : names) {
                if (name.startsWith(EMBEDDED_LIB_DIR)) {
                    hasArm64 = true;
                    String base = name.substring(EMBEDDED_LIB_DIR.length());
                    if (base.equals(LOADER_LIB_NAME) || base.startsWith(EMBEDDED_MOD_PREFIX)) {
                        alreadyPatched = true;
                    }
                }
            }
            if (!hasArm64) {
                throw new PatchException("input APK has no lib/arm64-v8a/ libraries; use a universal or arm64-v8a base APK");
            }
            if (alreadyPatched) {
                throw new PatchException("input APK already contains SurfLoader libraries");
            }

            String dexEntry = nextDexEntry(names);
            if (nameSet.contains(dexEntry)) {
                throw new PatchException("internal error: dex entry " + dexEntry + " already exists");
            }

            notifyProgress(listener, "Patching manifest");
            Axml.Document doc = Axml.parse(rawManifest);
            if (ManifestPatcher.hasBootstrapProvider(doc)) {
                throw new PatchException("input APK already contains the SurfLoader bootstrap provider");
            }
            String stockPackage = ManifestPatcher.stockPackage(doc);
            if (stockPackage == null || stockPackage.isEmpty()) {
                throw new PatchException("AndroidManifest.xml has no package attribute");
            }
            result.stockPackage = stockPackage;

            String newPackage = explicitNewPackage;
            if (newPackage == null) {
                newPackage = keepPackage ? stockPackage : defaultNewPackage(stockPackage);
            }
            if (newPackage.equals(stockPackage) && !keepPackage) {
                throw new PatchException("refusing to reuse the stock package ID without keep-package mode");
            }
            if (!isValidPackageName(newPackage)) {
                throw new PatchException("invalid package name: " + newPackage);
            }
            result.dexEntry = dexEntry;
            result.packageName = newPackage;

            String authority = newPackage + ".bootstrap";
            ManifestPatcher.Report report = ManifestPatcher.patch(
                    doc, newPackage, ManifestPatcher.BOOTSTRAP_CLASS, authority, true, true);
            result.manifestReport = report;
            byte[] patchedManifest = Axml.serialize(doc);

            notifyProgress(listener, "Patching resources and packaged assets");
            // resources.arsc must be uncompressed and 4-byte aligned so the
            // platform resource loader can mmap it, and its ResTable_package
            // name must match the renamed manifest package or
            // getIdentifier(..., getPackageName()) returns 0 (Unity crashes
            // with Resources$NotFoundException during player startup).
            byte[] arscBytes;
            Map<String, AssetReplacement> patchedAssets = new LinkedHashMap<>();
            try (ZipArchive stockArchive = new ZipArchive(stockApk)) {
                ByteBuffer content = stockArchive.getContent(ResourcesPatcher.RESOURCES_ENTRY);
                if (content == null) {
                    throw new PatchException("input APK has no resources.arsc");
                }
                arscBytes = new byte[content.remaining()];
                content.get(arscBytes);

                for (String assetName : new String[]{
                        ResourcesPatcher.ENVIRONMENT_BUILD_ENTRY,
                        ResourcesPatcher.GOOGLE_SERVICES_DESKTOP_ENTRY}) {
                    if (!nameSet.contains(assetName)) {
                        continue;
                    }
                    ByteBuffer assetBuf = stockArchive.getContent(assetName);
                    if (assetBuf == null) {
                        continue;
                    }
                    byte[] original = new byte[assetBuf.remaining()];
                    assetBuf.get(original);
                    byte[] patched = ResourcesPatcher.patchAsset(
                            assetName, original, stockPackage, newPackage);
                    if (patched != original) {
                        com.android.zipflinger.Entry stockAsset = stockEntries.get(assetName);
                        boolean compressed = stockAsset != null && stockAsset.isCompressed();
                        patchedAssets.put(assetName, new AssetReplacement(patched, compressed));
                    }
                }
            }
            if (!newPackage.equals(stockPackage)) {
                arscBytes = ResourcesPatcher.patchPackageName(arscBytes, stockPackage, newPackage);
            }

            notifyProgress(listener, "Repacking APK");
            // Build the output archive from an empty ZIP. Unchanged entries are
            // streamed (not recompressed) via ZipSource; new/replaced entries
            // are added explicitly. Stale v1 signatures and the old manifest
            // are dropped.
            writeEmptyZip(work);
            com.android.zipflinger.ZipSource source = new com.android.zipflinger.ZipSource(stockApk.toPath());
            for (Map.Entry<String, com.android.zipflinger.Entry> stockEntry : stockEntries.entrySet()) {
                String name = stockEntry.getKey();
                if (name.equals("AndroidManifest.xml")
                        || name.equals(ResourcesPatcher.RESOURCES_ENTRY)
                        || patchedAssets.containsKey(name)
                        || isSignatureFile(name)) {
                    continue;
                }
                // The patched app targets arm64-v8a only. Dropping other ABI
                // libraries keeps the output (and installer copy) much smaller
                // for universal stock APKs.
                if (name.startsWith("lib/") && !name.startsWith(EMBEDDED_LIB_DIR)) {
                    continue;
                }
                long alignment = 0L;
                if (!stockEntry.getValue().isCompressed()) {
                    // Uncompressed entries must be aligned; native libraries
                    // need 16 KB alignment for Android 15+ 16 KB page devices.
                    alignment = name.endsWith(".so") ? PAGE_ALIGNMENT_16K : 4L;
                }
                source.select(name, name, com.android.zipflinger.ZipSource.COMPRESSION_NO_CHANGE, alignment);
            }
            try (ZipArchive outArchive = new ZipArchive(work.toFile())) {
                outArchive.add(source);
                BytesSource arscSource =
                        new BytesSource(arscBytes, ResourcesPatcher.RESOURCES_ENTRY, 0);
                arscSource.align(4);
                outArchive.add(arscSource);
                for (Map.Entry<String, AssetReplacement> entry : patchedAssets.entrySet()) {
                    AssetReplacement replacement = entry.getValue();
                    BytesSource assetSource = new BytesSource(
                            replacement.data, entry.getKey(), replacement.compressed ? 6 : 0);
                    if (!replacement.compressed) {
                        assetSource.align(4);
                    }
                    outArchive.add(assetSource);
                }
                outArchive.add(new BytesSource(patchedManifest, "AndroidManifest.xml", 6));
                outArchive.add(new BytesSource(bootstrapDex, dexEntry, 6));
                BytesSource loaderSource =
                        new BytesSource(loaderSo.toPath(), EMBEDDED_LIB_DIR + LOADER_LIB_NAME, 0);
                loaderSource.align(PAGE_ALIGNMENT_16K);
                outArchive.add(loaderSource);
                for (Map.Entry<String, File> entry : modEntries.entrySet()) {
                    BytesSource modSource =
                            new BytesSource(entry.getValue().toPath(), entry.getKey(), 0);
                    modSource.align(PAGE_ALIGNMENT_16K);
                    outArchive.add(modSource);
                    result.embeddedMods.add(entry.getValue().getName());
                }
            }

            if (identity != null) {
                notifyProgress(listener, "Signing APK");
                ApkSignerUtil.sign(work.toFile(), outputApk, identity);
                Files.deleteIfExists(work);
                result.unsignedApk = null;
            } else {
                Files.move(work, outPath, StandardCopyOption.REPLACE_EXISTING);
                result.unsignedApk = outputApk;
            }
            return result;
        } finally {
            Files.deleteIfExists(work);
        }
    }

    private static final class AssetReplacement {
        final byte[] data;
        final boolean compressed;

        AssetReplacement(byte[] data, boolean compressed) {
            this.data = data;
            this.compressed = compressed;
        }
    }

    private static boolean isSignatureFile(String name) {
        if (!name.startsWith("META-INF/")) {
            return false;
        }
        String base = name.substring("META-INF/".length());
        if (base.contains("/")) {
            return false;
        }
        String upper = base.toUpperCase(java.util.Locale.ROOT);
        return upper.equals("MANIFEST.MF")
                || upper.endsWith(".SF")
                || upper.endsWith(".RSA")
                || upper.endsWith(".DSA")
                || upper.endsWith(".EC");
    }

    private static void notifyProgress(ProgressListener listener, String message) {
        if (listener != null) {
            listener.onProgress(message);
        }
    }

    /** Writes a valid empty ZIP archive (only an End-Of-Central-Directory record). */
    private static void writeEmptyZip(Path path) throws IOException {
        byte[] eocd = new byte[]{
                0x50, 0x4B, 0x05, 0x06,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
        };
        Files.write(path, eocd);
    }

    static String nextDexEntry(List<String> names) {
        Set<Integer> numbers = new HashSet<>();
        numbers.add(1); // classes.dex always exists in the base APK
        int highest = 1;
        for (String name : names) {
            Matcher matcher = DEX_PATTERN.matcher(name);
            if (!matcher.matches()) {
                continue;
            }
            String digits = matcher.group(1);
            int index = digits.isEmpty() ? 1 : Integer.parseInt(digits);
            if (index < 1) {
                continue;
            }
            numbers.add(index);
            if (index > highest) {
                highest = index;
            }
        }
        for (int index = 1; index <= highest; index++) {
            if (!numbers.contains(index)) {
                return dexName(index);
            }
        }
        return dexName(highest + 1);
    }

    private static String dexName(int index) {
        return index == 1 ? "classes.dex" : "classes" + index + ".dex";
    }

    public static String embeddedModEntryName(String fileName) throws PatchException {
        String base = new File(fileName).getName();
        if (base.contains("/") || base.contains("\\")) {
            throw new PatchException("invalid mod filename: " + fileName);
        }
        if (!base.endsWith(".so")) {
            throw new PatchException("mod " + fileName + " must be a .so file");
        }
        if (!base.startsWith(EMBEDDED_MOD_PREFIX)) {
            if (base.startsWith("lib")) {
                base = EMBEDDED_MOD_PREFIX + base.substring("lib".length());
            } else {
                base = EMBEDDED_MOD_PREFIX + base;
            }
        }
        if (base.equals(EMBEDDED_MOD_PREFIX + ".so")) {
            throw new PatchException("invalid mod filename: " + fileName);
        }
        return EMBEDDED_LIB_DIR + base;
    }

    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    public static boolean isValidPackageName(String name) {
        return name != null && PACKAGE_PATTERN.matcher(name).matches();
    }

    public static void validateArm64Elf(Path path) throws IOException, PatchException {
        byte[] header = new byte[20];
        try (InputStream in = Files.newInputStream(path)) {
            int read = 0;
            while (read < header.length) {
                int n = in.read(header, read, header.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            if (read < 20 || header[0] != 0x7F || header[1] != 'E' || header[2] != 'L' || header[3] != 'F') {
                throw new PatchException(path.getFileName() + " is not an ELF shared library");
            }
            if (header[4] != 2) {
                throw new PatchException(path.getFileName() + " is not a 64-bit (arm64-v8a) ELF");
            }
            int machine = (header[18] & 0xFF) | ((header[19] & 0xFF) << 8);
            if (machine != 0xB7) {
                throw new PatchException(path.getFileName() + " is not an AArch64 ELF");
            }
        }
    }

    public static void validateDex(Path path) throws IOException, PatchException {
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(path)) {
            if (in.read(magic) != 4 || magic[0] != 'd' || magic[1] != 'e' || magic[2] != 'x' || magic[3] != '\n') {
                throw new PatchException(path.getFileName() + " is not a DEX file");
            }
        }
    }
}

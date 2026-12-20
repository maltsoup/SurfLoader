package dev.surfloader.manager.patcher;

import com.android.apksig.ApkVerifier;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** End-to-end JVM tests for the on-device patcher and signing pipeline. */
@RunWith(JUnit4.class)
public class ApkPatcherTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = ApkPatcherTest.class.getResourceAsStream(name)) {
            assertNotNull("missing test resource " + name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static File distDir() {
        String configured = System.getProperty("surfloader.dist");
        if (configured != null && !configured.isEmpty()) {
            return new File(configured);
        }
        return new File("../../dist");
    }

    private File loader() {
        File f = new File(new File(distDir(), "arm64-v8a"), "libsurfloader.so");
        Assume.assumeTrue("run scripts/build_native.sh first: " + f, f.isFile());
        return f;
    }

    private File demoMod() {
        File f = new File(new File(distDir(), "arm64-v8a"), "libslmod_demo.so");
        Assume.assumeTrue("run scripts/build_native.sh first: " + f, f.isFile());
        return f;
    }

    private File bootstrap() {
        File f = new File(distDir(), "bootstrap.dex");
        Assume.assumeTrue("run scripts/build_bootstrap.sh first: " + f, f.isFile());
        return f;
    }

    private static byte[] fakeArm64Elf() {
        byte[] elf = new byte[64];
        elf[0] = 0x7F;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = 2; // 64-bit
        elf[18] = (byte) 0xB7; // EM_AARCH64
        elf[19] = 0;
        return elf;
    }

    private static byte[] fakeX86Elf() {
        byte[] elf = fakeArm64Elf();
        elf[18] = 0x3E;
        return elf;
    }

    private static void put(ZipOutputStream zos, String name, byte[] data, boolean stored) throws Exception {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(1577836800000L);
        if (stored) {
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(data);
            entry.setCrc(crc.getValue());
        } else {
            entry.setMethod(ZipEntry.DEFLATED);
        }
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }

    private File stockApk(String name, boolean withClasses2, boolean withClasses4,
                          boolean withDex, boolean withArm64) throws Exception {
        File apk = new File(tmp.getRoot(), name);
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk))) {
            put(zos, "AndroidManifest.xml", resource("/gamepresence-manifest.bin"), false);
            if (withDex) {
                byte[] dex = "dex\n035\0".getBytes(StandardCharsets.ISO_8859_1);
                put(zos, "classes.dex", dex, false);
            }
            if (withClasses2) {
                put(zos, "classes2.dex", new byte[]{'d', 'e', 'x', '\n', '0', '3', '5', 0}, false);
            }
            if (withClasses4) {
                put(zos, "classes4.dex", new byte[]{'d', 'e', 'x', '\n', '0', '3', '5', 0}, false);
            }
            if (withArm64) {
                put(zos, "lib/arm64-v8a/libdummy.so", fakeArm64Elf(), true);
                // Universal stock APKs carry other ABIs; the patched output is
                // arm64-only and must drop them.
                put(zos, "lib/armeabi-v7a/libdummy.so", fakeArm64Elf(), true);
            }
            put(zos, "resources.arsc", resource("/gamepresence-resources.arsc"), false);
            put(zos, "assets/environments/environment_build.json",
                    ("{\"amazonApplicationIdentifier\":\"com.gamepresence\","
                            + "\"androidApplicationIdentifier\":\"com.gamepresence\"}")
                            .getBytes(StandardCharsets.UTF_8), true);
            put(zos, "assets/google-services-desktop.json",
                    "{\r\n  \"client\": [{\"android_client_info\": {\"package_name\": \"com.gamepresence\"}}]\r\n}"
                            .getBytes(StandardCharsets.UTF_8), true);
            put(zos, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8), false);
            put(zos, "META-INF/CERT.SF", "Signature-Version: 1.0\n".getBytes(StandardCharsets.UTF_8), false);
            put(zos, "META-INF/CERT.RSA", "not really a signature".getBytes(StandardCharsets.UTF_8), false);
            put(zos, "META-INF/com/android/build/gradle/app-metadata.properties",
                    "appMetadataVersion=1.1\n".getBytes(StandardCharsets.UTF_8), false);
            put(zos, "res/layout/main.xml", "<layout/>".getBytes(StandardCharsets.UTF_8), false);
        }
        return apk;
    }

    private ApkPatcher.Result patchUnsigned(File stock, File out, List<File> mods) throws Exception {
        return ApkPatcher.patch(stock, out, loader(), bootstrap(), mods, null, false, null, null);
    }

    private static Set<String> entryNames(File apk) throws Exception {
        Set<String> names = new HashSet<>();
        try (ZipFile zf = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                names.add(en.nextElement().getName());
            }
        }
        return names;
    }

    @Test
    public void patchRepackAndManifest() throws Exception {
        File stock = stockApk("stock.apk", true, true, true, true);
        File out = new File(tmp.getRoot(), "patched.apk");
        ApkPatcher.Result result = patchUnsigned(stock, out, Collections.singletonList(demoMod()));

        assertEquals("classes3.dex", result.dexEntry);
        assertEquals("com.gamepresence", result.stockPackage);
        assertEquals("com.gamepresence.surfloader", result.packageName);
        assertNotNull(result.manifestReport);
        assertTrue(result.manifestReport.packageRenamed);
        assertTrue(result.manifestReport.providerAdded);
        assertEquals(Collections.singletonList("libslmod_demo.so"), result.embeddedMods);
        assertEquals("com.gamepresence.surfloader", ManifestPatcher.describe(
                Axml.parse(readEntry(out, "AndroidManifest.xml"))).packageName);

        try (ZipFile zf = new ZipFile(out)) {
            byte[] manifest = readAll(zf.getInputStream(zf.getEntry("AndroidManifest.xml")));
            Axml.Document doc = Axml.parse(manifest);
            assertEquals("com.gamepresence.surfloader", doc.root.getString("package", ""));
            Axml.Element app = doc.root.first("application");
            assertEquals("true", app.getString("extractNativeLibs"));
            assertTrue(app.children.get(0) instanceof Axml.Element);
            Axml.Element provider = (Axml.Element) app.children.get(0);
            assertEquals("provider", provider.name);
            assertEquals(ManifestPatcher.BOOTSTRAP_CLASS, provider.getString("name"));
            assertEquals("com.gamepresence.surfloader.bootstrap",
                    provider.getString("authorities"));
            assertEquals("false", provider.getString("exported"));
            assertEquals("com.gamepresence.App", app.getString("name"));
            assertEquals("com.gamepresence.MainActivity",
                    app.findChildren("activity").get(0).getString("name"));

            // Bootstrap dex gets the next free classesN slot.
            assertArrayEquals(Files.readAllBytes(bootstrap().toPath()),
                    readAll(zf.getInputStream(zf.getEntry("classes3.dex"))));
            ZipEntry loaderEntry = zf.getEntry("lib/arm64-v8a/libsurfloader.so");
            assertNotNull(loaderEntry);
            assertEquals(ZipEntry.STORED, loaderEntry.getMethod());
            assertArrayEquals(Files.readAllBytes(loader().toPath()),
                    readAll(zf.getInputStream(loaderEntry)));
            ZipEntry modEntry = zf.getEntry("lib/arm64-v8a/libslmod_demo.so");
            assertNotNull(modEntry);
            assertEquals(ZipEntry.STORED, modEntry.getMethod());
            assertArrayEquals(Files.readAllBytes(demoMod().toPath()),
                    readAll(zf.getInputStream(modEntry)));
            assertEquals(ZipEntry.STORED, zf.getEntry("resources.arsc").getMethod());
            assertEquals("com.gamepresence.surfloader",
                    ResourcesPatcher.readPackageName(readAll(zf.getInputStream(zf.getEntry("resources.arsc")))));
            String envJson = new String(readAll(zf.getInputStream(
                    zf.getEntry("assets/environments/environment_build.json"))), StandardCharsets.UTF_8);
            assertTrue(envJson.contains("\"androidApplicationIdentifier\":\"com.gamepresence.surfloader\""));
            assertTrue(envJson.contains("\"amazonApplicationIdentifier\":\"com.gamepresence\""));
            String googleJson = new String(readAll(zf.getInputStream(
                    zf.getEntry("assets/google-services-desktop.json"))), StandardCharsets.UTF_8);
            assertTrue(googleJson.contains("\"package_name\": \"com.gamepresence.surfloader\""));
            assertTrue(googleJson.contains("\r\n"));
            assertEquals(ZipEntry.STORED, zf.getEntry("assets/environments/environment_build.json").getMethod());

            // Stale JAR signatures are dropped; unrelated metadata stays.
            Set<String> names = entryNames(out);
            assertFalse(names.contains("META-INF/MANIFEST.MF"));
            assertFalse(names.contains("META-INF/CERT.SF"));
            assertFalse(names.contains("META-INF/CERT.RSA"));
            assertTrue(names.contains("META-INF/com/android/build/gradle/app-metadata.properties"));
            assertTrue(names.contains("res/layout/main.xml"));
            // Only arm64-v8a libraries are kept in the patched APK.
            assertTrue(names.contains("lib/arm64-v8a/libdummy.so"));
            assertFalse(names.contains("lib/armeabi-v7a/libdummy.so"));
            assertTrue(names.contains("classes.dex"));
            assertTrue(names.contains("classes2.dex"));
            assertTrue(names.contains("classes4.dex"));
            assertTrue(names.contains("res/layout/main.xml"));
        }

        // Patching an already patched APK must be refused.
        try {
            patchUnsigned(out, new File(tmp.getRoot(), "double.apk"), Collections.emptyList());
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("already"));
        }

        // If Android build-tools are available, validate the repack with the
        // real zipalign checker (16 KB page alignment for uncompressed libs).
        File zipalign = findZipalign();
        if (zipalign != null) {
            try {
                Process p = new ProcessBuilder(zipalign.getAbsolutePath(),
                        "-c", "-P", "16", "-v", "4", out.getAbsolutePath())
                        .redirectErrorStream(true).start();
                ByteArrayOutputStream log = new ByteArrayOutputStream();
                try (InputStream ins = p.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = ins.read(buf)) > 0) {
                        log.write(buf, 0, n);
                    }
                }
                int rc = p.waitFor();
                assertEquals("zipalign failed: " + log, 0, rc);
            } catch (Exception e) {
                fail("zipalign check failed: " + e);
            }
        }
    }

    private static File findZipalign() {
        String sdk = System.getenv("ANDROID_HOME");
        if (sdk == null || sdk.isEmpty()) {
            sdk = System.getenv("ANDROID_SDK_ROOT");
        }
        if (sdk == null || sdk.isEmpty()) {
            return null;
        }
        File buildTools = new File(sdk, "build-tools");
        File[] versions = buildTools.listFiles(File::isDirectory);
        if (versions == null) {
            return null;
        }
        Arrays.sort(versions, (a, b) -> b.getName().compareTo(a.getName()));
        for (File version : versions) {
            File tool = new File(version, "zipalign");
            if (tool.isFile() && tool.canExecute()) {
                return tool;
            }
        }
        return null;
    }

    @Test
    public void keepAndExplicitPackage() throws Exception {
        File stock = stockApk("stock.apk", false, false, true, true);
        File kept = new File(tmp.getRoot(), "kept.apk");
        ApkPatcher.Result result = ApkPatcher.patch(
                stock, kept, loader(), bootstrap(), Collections.emptyList(), null, true, null, null);
        assertEquals("com.gamepresence", result.packageName);
        assertFalse(result.manifestReport.packageRenamed);
        Axml.Element provider = (Axml.Element) Axml.parse(readEntry(kept, "AndroidManifest.xml"))
                .root.first("application").children.get(0);
        assertEquals("com.gamepresence.bootstrap", provider.getString("authorities"));
        assertEquals("com.gamepresence",
                ResourcesPatcher.readPackageName(readEntry(kept, "resources.arsc")));
        String keptEnv = new String(readEntry(kept, "assets/environments/environment_build.json"),
                StandardCharsets.UTF_8);
        assertTrue(keptEnv.contains("\"androidApplicationIdentifier\":\"com.gamepresence\""));

        File custom = new File(tmp.getRoot(), "custom.apk");
        ApkPatcher.Result r2 = ApkPatcher.patch(
                stock, custom, loader(), bootstrap(), Collections.emptyList(), "com.example.custom", false, null, null);
        assertEquals("com.example.custom", r2.packageName);
        assertEquals("com.example.custom", Axml.parse(readEntry(custom, "AndroidManifest.xml"))
                .root.getString("package", ""));
        assertEquals("com.example.custom.bootstrap",
                ((Axml.Element) Axml.parse(readEntry(custom, "AndroidManifest.xml"))
                        .root.first("application").children.get(0)).getString("authorities"));
        assertEquals("com.example.custom",
                ResourcesPatcher.readPackageName(readEntry(custom, "resources.arsc")));
        String customEnv = new String(readEntry(custom, "assets/environments/environment_build.json"),
                StandardCharsets.UTF_8);
        assertTrue(customEnv.contains("\"androidApplicationIdentifier\":\"com.example.custom\""));
        assertTrue(customEnv.contains("\"amazonApplicationIdentifier\":\"com.gamepresence\""));
    }

    @Test
    public void rejectsBadInputs() throws Exception {
        File out = new File(tmp.getRoot(), "out.apk");
        File stock = stockApk("stock.apk", false, false, true, true);

        expectPatchError(stockApk("nodex.apk", false, false, false, true), out, Collections.emptyList(), null, false);
        expectPatchError(stockApk("noarm.apk", false, false, true, false), out, Collections.emptyList(), null, false);
        expectPatchError(new File(tmp.getRoot(), "missing.apk"), out, Collections.emptyList(), null, false);
        expectPatchError(stock, stock, Collections.emptyList(), null, false);
        expectPatchError(stock, out, Collections.emptyList(), "nodots", false);
        // Refuses to silently reuse the stock package without keep-package.
        expectPatchError(stock, out, Collections.emptyList(), "com.gamepresence", false);

        File badMod = new File(tmp.getRoot(), "bad.so");
        Files.write(badMod.toPath(), fakeX86Elf());
        try {
            ApkPatcher.patch(stock, out, loader(), bootstrap(),
                    Collections.singletonList(badMod), null, false, null, null);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().contains("AArch64") || expected.getMessage().contains("arm64"));
        }

        // libdup.so and dup.so both map to libslmod_dup.so.
        File dupA = new File(tmp.getRoot(), "libdup.so");
        File dupB = new File(tmp.getRoot(), "dup.so");
        Files.copy(demoMod().toPath(), dupA.toPath());
        Files.copy(demoMod().toPath(), dupB.toPath());
        try {
            ApkPatcher.patch(stock, out, loader(), bootstrap(),
                    Arrays.asList(dupA, dupB), null, false, null, null);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().contains("duplicate"));
        }
    }

    private void expectPatchError(File stock, File out, List<File> mods, String pkg, boolean keep) {
        try {
            ApkPatcher.patch(stock, out, loader(), bootstrap(), mods, pkg, keep, null, null);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertNotNull(expected.getMessage());
        } catch (Exception other) {
            fail("unexpected exception: " + other);
        }
    }

    @Test
    public void dexNumberingAndNamingHelpers() throws Exception {
        List<String> names = Arrays.asList("classes.dex", "classes2.dex", "classes4.dex");
        assertEquals("classes3.dex", ApkPatcher.nextDexEntry(names));
        assertEquals("classes2.dex", ApkPatcher.nextDexEntry(Arrays.asList("classes.dex", "classes4.dex")));
        assertEquals("classes2.dex", ApkPatcher.nextDexEntry(Collections.singletonList("classes.dex")));

        assertEquals("lib/arm64-v8a/libslmod_foo.so", ApkPatcher.embeddedModEntryName("libfoo.so"));
        assertEquals("lib/arm64-v8a/libslmod_foo.so", ApkPatcher.embeddedModEntryName("foo.so"));
        assertEquals("lib/arm64-v8a/libslmod_bar.so", ApkPatcher.embeddedModEntryName("libslmod_bar.so"));
        assertEquals("lib/arm64-v8a/libslmod_foo.so", ApkPatcher.embeddedModEntryName("/some/dir/libfoo.so"));
        try {
            ApkPatcher.embeddedModEntryName("foo.txt");
            fail("expected PatchException");
        } catch (PatchException expected) {
            // expected
        }
        try {
            ApkPatcher.embeddedModEntryName("lib.so");
            fail("expected PatchException");
        } catch (PatchException expected) {
            // expected
        }

        assertTrue(ApkPatcher.isValidPackageName("dev.surfloader.manager"));
        assertTrue(ApkPatcher.isValidPackageName("a.b"));
        assertFalse(ApkPatcher.isValidPackageName("nodots"));
        assertFalse(ApkPatcher.isValidPackageName("1abc.def"));
        assertFalse(ApkPatcher.isValidPackageName("com..x"));
        assertFalse(ApkPatcher.isValidPackageName("com.x."));
        assertFalse(ApkPatcher.isValidPackageName("com.1x"));
        assertFalse(ApkPatcher.isValidPackageName(""));
        assertFalse(ApkPatcher.isValidPackageName(null));
    }

    @Test
    public void signingIdentityPersistsAndSignsV1V2V3() throws Exception {
        Path dir = tmp.newFolder("signing").toPath();
        SigningIdentity first = SigningIdentity.loadOrCreate(dir);
        assertTrue(Files.isRegularFile(dir.resolve("signing.p12")));
        assertTrue(Files.isRegularFile(dir.resolve("signing.pass")));

        SigningIdentity second = SigningIdentity.loadOrCreate(dir);
        assertArrayEquals(first.privateKey.getEncoded(), second.privateKey.getEncoded());
        assertArrayEquals(first.certificate.getEncoded(), second.certificate.getEncoded());
        assertTrue(first.certificate.getSubjectX500Principal().getName().contains("CN=SurfLoader"));
        assertTrue(first.certificate.getNotAfter().after(first.certificate.getNotBefore()));

        File stock = stockApk("stock.apk", false, false, true, true);
        File output = new File(tmp.getRoot(), "signed.apk");
        ApkPatcher.Result result = ApkPatcher.patch(
                stock, output, loader(), bootstrap(), Collections.singletonList(demoMod()),
                null, false, null, second);
        assertEquals(output, result.outputApk);

        ApkVerifier.Result verified = new ApkVerifier.Builder(output).build().verify();
        assertTrue("APK verification failed: " + verified.getErrors(), verified.isVerified());
        // The fixture manifest targets minSdk 26, so apksig only verifies v2/v3
        // by default; force a pre-N minSdk to also verify the v1 JAR signature.
        assertFalse(verified.getV2SchemeSigners().isEmpty());
        assertFalse(verified.getV3SchemeSigners().isEmpty());
        ApkVerifier.Result verifiedWithV1 = new ApkVerifier.Builder(output)
                .setMinCheckedPlatformVersion(23)
                .build()
                .verify();
        assertTrue("APK verification (v1) failed: " + verifiedWithV1.getErrors(),
                verifiedWithV1.isVerified());
        assertFalse(verifiedWithV1.getV1SchemeSigners().isEmpty());
        assertFalse(verifiedWithV1.getV2SchemeSigners().isEmpty());
        assertFalse(verifiedWithV1.getV3SchemeSigners().isEmpty());
        assertArrayEquals(second.certificate.getEncoded(),
                verified.getSignerCertificates().get(0).getEncoded());
        // Signing consumed the work file and left the companion package intact.
        assertEquals("com.gamepresence.surfloader",
                ManifestPatcher.describe(Axml.parse(readEntry(output, "AndroidManifest.xml"))).packageName);
    }

    private static byte[] readEntry(File apk, String name) throws Exception {
        try (ZipFile zf = new ZipFile(apk)) {
            ZipEntry entry = zf.getEntry(name);
            assertNotNull("missing entry " + name, entry);
            return readAll(zf.getInputStream(entry));
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream ins = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = ins.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }
}

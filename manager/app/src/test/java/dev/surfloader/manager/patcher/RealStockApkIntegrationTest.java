package dev.surfloader.manager.patcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.android.apksig.ApkVerifier;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Opt-in integration test against a real Subway Surfers APK:
 * {@code ./gradlew :app:testDebugUnitTest -Psurfloader.realStock=/path/to/stock.apk}.
 * Skipped when no stock APK path is provided.
 */
public class RealStockApkIntegrationTest {
    @Test
    public void patchesAndSignsRealStockApk() throws Exception {
        String realPath = System.getProperty("surfloader.realStock");
        if (realPath == null || realPath.isEmpty()) {
            realPath = System.getenv("SURFLOADER_REAL_STOCK_APK");
        }
        Assume.assumeTrue("surfloader.realStock not set",
                realPath != null && new File(realPath).isFile());
        File dist = new File(System.getProperty("surfloader.dist", "../dist"));
        File loader = new File(dist, "arm64-v8a/libsurfloader.so");
        File bootstrap = new File(dist, "bootstrap.dex");
        Assume.assumeTrue(loader.isFile());
        Assume.assumeTrue(bootstrap.isFile());

        Path tmp = Files.createTempDirectory("sl-real-stock-test");
        try {
            File stock = new File(realPath);
            File output = tmp.resolve("patched.apk").toFile();
            SigningIdentity identity = SigningIdentity.loadOrCreate(tmp.resolve("signing"));
            ApkPatcher.Result result = ApkPatcher.patch(
                    stock, output, loader, bootstrap, Collections.emptyList(),
                    null, false, null, identity);

            assertEquals("com.kiloo.subwaysurf", result.stockPackage);
            assertEquals("com.kiloo.subwaysurf.surfloader", result.packageName);
            assertTrue(result.dexEntry.startsWith("classes") && result.dexEntry.endsWith(".dex"));

            try (ZipFile zf = new ZipFile(output)) {
                ZipEntry manifestEntry = zf.getEntry("AndroidManifest.xml");
                assertNotNull(manifestEntry);
                byte[] rawManifest;
                try (InputStream in = zf.getInputStream(manifestEntry)) {
                    rawManifest = readAll(in);
                }
                Axml.Document doc = Axml.parse(rawManifest);
                assertEquals("com.kiloo.subwaysurf.surfloader",
                        ManifestPatcher.stockPackage(doc));
                assertTrue(ManifestPatcher.hasBootstrapProvider(doc));
                assertEquals("true", doc.root.first("application").getString("extractNativeLibs"));
                assertNotNull(zf.getEntry(result.dexEntry));
                assertNotNull(zf.getEntry("lib/arm64-v8a/libsurfloader.so"));
                assertEquals(ZipEntry.STORED, zf.getEntry("resources.arsc").getMethod());
                assertEquals(ZipEntry.STORED,
                        zf.getEntry("lib/arm64-v8a/libsurfloader.so").getMethod());
                assertEquals("com.kiloo.subwaysurf.surfloader",
                        ResourcesPatcher.readPackageName(readAll(zf.getInputStream(zf.getEntry("resources.arsc")))));
                byte[] envAsset = readAll(zf.getInputStream(
                        zf.getEntry("assets/environments/environment_build.json")));
                String envText = new String(envAsset, java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(envText.contains(
                        "\"androidApplicationIdentifier\":\"com.kiloo.subwaysurf.surfloader\""));
                byte[] googleAsset = readAll(zf.getInputStream(
                        zf.getEntry("assets/google-services-desktop.json")));
                String googleText = new String(googleAsset, java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(googleText.contains("\"package_name\": \"com.kiloo.subwaysurf.surfloader\""));

                Enumeration<? extends ZipEntry> entries = zf.entries();
                boolean hasArm64 = false;
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.startsWith("lib/arm64-v8a/")) {
                        hasArm64 = true;
                    }
                    assertFalse("non-arm64 lib must be dropped: " + name,
                            name.startsWith("lib/") && !name.startsWith("lib/arm64-v8a/"));
                }
                assertTrue(hasArm64);
            }

            ApkVerifier.Result verified = new ApkVerifier.Builder(output).build().verify();
            assertTrue("real APK verification failed: " + verified.getErrors(),
                    verified.isVerified());
            assertFalse(verified.getV2SchemeSigners().isEmpty());
            assertFalse(verified.getV3SchemeSigners().isEmpty());
        } finally {
            deleteTree(tmp);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void deleteTree(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }
}

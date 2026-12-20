package dev.surfloader.manager.patcher;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

public class ResourcesPatcherTest {
    private static byte[] resource(String name) throws Exception {
        try (InputStream in = ResourcesPatcherTest.class.getResourceAsStream(name)) {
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

    @Test
    public void renamesPackageWithZeroPaddingAndSameSize() throws Exception {
        byte[] fixture = resource("/gamepresence-resources.arsc");
        assertEquals("com.gamepresence", ResourcesPatcher.readPackageName(fixture));
        byte[] patched = ResourcesPatcher.patchPackageName(
                fixture, "com.gamepresence", "com.gamepresence.surfloader");
        assertEquals(fixture.length, patched.length);
        assertEquals("com.gamepresence.surfloader", ResourcesPatcher.readPackageName(patched));

        // The fixed 256-byte name array is zero-padded after the new name.
        int nameOffset = find(patched, "com.gamepresence.surfloader".getBytes("UTF-16LE"));
        int expectedLength = "com.gamepresence.surfloader".length() * 2;
        for (int i = 0; i < 8; i++) {
            assertEquals(0, patched[nameOffset + expectedLength + i]);
        }

        // keep-package mode is a byte-identical copy.
        byte[] same = ResourcesPatcher.patchPackageName(fixture, "com.gamepresence", "com.gamepresence");
        assertArrayEquals(fixture, same);
    }

    @Test
    public void rejectsInvalidResourceTables() throws Exception {
        byte[] fixture = resource("/gamepresence-resources.arsc");
        expectError(fixture, "com.nonexistent", "com.example.newpkg");
        expectError(fixture, "com.gamepresence", repeat('x', 128));
        expectError(new byte[]{1, 2, 3, 4}, "com.gamepresence", "com.example.newpkg");
        expectError(new byte[0], "com.gamepresence", "com.example.newpkg");
    }

    @Test
    public void patchesPackagedAssetIdentifiersPreservingOtherFields() throws Exception {
        String env = "{\"androidApplicationIdentifier\":\"com.gamepresence\","
                + "\"amazonApplicationIdentifier\":\"com.gamepresence\","
                + "\"iosApplicationIdentifier\":\"com.gamepresence.ios\"}";
        byte[] patchedEnv = ResourcesPatcher.patchAsset(
                ResourcesPatcher.ENVIRONMENT_BUILD_ENTRY,
                env.getBytes("UTF-8"), "com.gamepresence", "com.gamepresence.surfloader");
        String envText = new String(patchedEnv, "UTF-8");
        assertEquals(true, envText.contains(
                "\"androidApplicationIdentifier\":\"com.gamepresence.surfloader\""));
        assertEquals(true, envText.contains(
                "\"amazonApplicationIdentifier\":\"com.gamepresence\""));
        assertEquals(true, envText.contains(
                "\"iosApplicationIdentifier\":\"com.gamepresence.ios\""));

        String google = "{\r\n  \"client\": [{\r\n    \"client_info\": {\r\n"
                + "      \"android_client_info\": {\r\n"
                + "        \"package_name\": \"com.gamepresence\"\r\n"
                + "      }\r\n    }\r\n  }]\r\n}";
        byte[] patchedGoogle = ResourcesPatcher.patchAsset(
                ResourcesPatcher.GOOGLE_SERVICES_DESKTOP_ENTRY,
                google.getBytes("UTF-8"), "com.gamepresence", "com.gamepresence.surfloader");
        String googleText = new String(patchedGoogle, "UTF-8");
        assertEquals(true, googleText.contains("\"package_name\": \"com.gamepresence.surfloader\""));
        assertEquals(true, googleText.contains("\r\n"));

        // Unrelated entries pass through untouched.
        byte[] other = "{\"package_name\":\"com.gamepresence\"}".getBytes("UTF-8");
        assertArrayEquals(other, ResourcesPatcher.patchAsset(
                "assets/other.json", other, "com.gamepresence", "com.gamepresence.surfloader"));
    }

    private static void expectError(byte[] data, String oldPackage, String newPackage) {
        try {
            ResourcesPatcher.patchPackageName(data, oldPackage, newPackage);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    private static int find(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}

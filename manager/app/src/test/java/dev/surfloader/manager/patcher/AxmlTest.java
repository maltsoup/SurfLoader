package dev.surfloader.manager.patcher;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Mirrors tests/test_axml.py; runnable on a host JVM. */
@RunWith(JUnit4.class)
public class AxmlTest {

    static byte[] fixtureManifest() throws Exception {
        try (InputStream in = AxmlTest.class.getResourceAsStream("/gamepresence-manifest.bin")) {
            assertNotNull("gamepresence-manifest.bin fixture missing", in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    @Test
    public void parseRealManifest() throws Exception {
        Axml.Document doc = Axml.parse(fixtureManifest());
        assertEquals("manifest", doc.root.name);
        assertEquals("com.gamepresence", doc.root.getString("package", ""));
        assertEquals("0.4", doc.root.getString("versionName"));
        assertEquals("4", doc.root.getString("versionCode"));

        Axml.Element app = doc.root.first("application");
        assertNotNull(app);
        assertEquals("com.gamepresence.App", app.getString("name"));
        assertEquals("false", app.getString("extractNativeLibs"));

        assertEquals(1, doc.root.findChildren("application").size());
        assertEquals("com.discord", doc.root.findChildren("queries").get(0).findChildren("package").get(0).getString("name"));

        // Resource map must identify the framework attributes we check/edit.
        assertEquals(Integer.valueOf(Axml.ATTR_NAME), doc.attrResIds.get("name"));
        assertEquals(Integer.valueOf(Axml.ATTR_EXTRACT_NATIVE_LIBS), doc.attrResIds.get("extractNativeLibs"));
    }

    @Test
    public void roundtripSemanticsAndDeterminism() throws Exception {
        Axml.Document doc = Axml.parse(fixtureManifest());
        byte[] blob = Axml.serialize(doc);
        assertEquals(0x03, blob[0] & 0xFF);
        assertEquals(0x00, blob[1] & 0xFF);
        assertEquals(0x08, blob[2] & 0xFF);
        assertEquals(0x00, blob[3] & 0xFF);

        Axml.Document reparsed = Axml.parse(blob);
        assertEquals("manifest", reparsed.root.name);
        assertEquals("com.gamepresence", reparsed.root.getString("package", ""));
        assertEquals("0.4", reparsed.root.getString("versionName"));
        assertEquals("4", reparsed.root.getString("versionCode"));
        Axml.Element app = reparsed.root.first("application");
        assertEquals("com.gamepresence.App", app.getString("name"));
        assertEquals("false", app.getString("extractNativeLibs"));
        assertEquals(
                app.findChildren("activity").get(0).getString("name"),
                "com.gamepresence.MainActivity");
        assertArrayEquals(blob, Axml.serialize(reparsed));
    }

    @Test
    public void roundtripTypedValuesAndCdata() throws Exception {
        Axml.Document doc = Axml.parse(fixtureManifest());
        Axml.Element app = doc.root.first("application");
        app.setAttr(new Axml.Attr("", "customInt", null, Axml.TYPE_INT_DEC, 123, null));
        app.setAttr(new Axml.Attr("", "customBool", null, Axml.TYPE_INT_BOOLEAN, 0xFFFFFFFF, null));
        Axml.Element provider = new Axml.Element("", "provider");
        provider.setAttr(new Axml.Attr(Axml.ANDROID_NS, "name", null, Axml.TYPE_STRING, 0, "dev.test.P"));
        provider.setAttr(new Axml.Attr(Axml.ANDROID_NS, "authorities", null, Axml.TYPE_STRING, 0, "a;b"));
        provider.children.add("some text");
        app.children.add(0, provider);

        Axml.Document reparsed = Axml.parse(Axml.serialize(doc));
        Axml.Element app2 = reparsed.root.first("application");
        assertEquals("123", app2.getString("customInt", ""));
        assertEquals("true", app2.getString("customBool", ""));
        Axml.Element provider2 = app2.findChildren("provider").get(0);
        assertEquals("dev.test.P", provider2.getString("name"));
        assertEquals("a;b", provider2.getString("authorities"));
        assertEquals("some text", provider2.children.get(0));
    }

    @Test
    public void rejectsGarbage() {
        try {
            Axml.parse(new byte[0]);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
        try {
            Axml.parse("not an axml file".getBytes(StandardCharsets.UTF_8));
            fail("expected PatchException");
        } catch (PatchException expected) {
            // expected
        }
        try {
            Axml.parse(new byte[]{0x03, 0x00, 0x08, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F});
            fail("expected PatchException");
        } catch (PatchException expected) {
            // expected
        }
    }
}

package dev.surfloader.manager.patcher;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Mirrors tests/test_manifest.py. */
@RunWith(JUnit4.class)
public class ManifestPatcherTest {
    private static final String BOOTSTRAP = ManifestPatcher.BOOTSTRAP_CLASS;

    private static Axml.Attr sattr(String name, String value) {
        return sattr(name, value, Axml.ANDROID_NS);
    }

    private static Axml.Attr sattr(String name, String value, String namespace) {
        return new Axml.Attr(namespace, name, null, Axml.TYPE_STRING, 0, value);
    }

    private static Axml.Element el(String name, Axml.Attr... attrs) {
        Axml.Element element = new Axml.Element("", name);
        for (Axml.Attr attr : attrs) {
            element.setAttr(attr);
        }
        return element;
    }

    private static Axml.Document renameDocument() throws Exception {
        Axml.Element root = el("manifest", sattr("package", "com.example.game", ""));
        root.setAttr(new Axml.Attr(Axml.ANDROID_NS, "versionName", null, Axml.TYPE_STRING, 0, "1.2.3"));
        root.children.add(el("permission", sattr("name", "com.example.game.permission.C2D")));
        root.children.add(el("permission", sattr("name", "com.example.game.permission.OTHER")));
        root.children.add(el("uses-permission", sattr("name", "com.example.game.permission.C2D")));
        root.children.add(el("uses-permission", sattr("name", "android.permission.INTERNET")));

        Axml.Element queries = el("queries");
        queries.children.add(el("package", sattr("name", "com.example.game")));
        queries.children.add(el("package", sattr("name", "com.other.app")));
        root.children.add(queries);

        Axml.Element app = el("application",
                sattr("name", ".GameApp"),
                sattr("backupAgent", ".BackupAgent"),
                sattr("appComponentFactory", ".Factory"),
                sattr("manageSpaceActivity", ".Manage"),
                sattr("process", "com.example.game:game"),
                sattr("taskAffinity", "com.example.game"));
        app.children.add(el("activity",
                sattr("name", ".MainActivity"),
                sattr("parentActivityName", ".ParentActivity"),
                sattr("taskAffinity", ":inner")));
        app.children.add(el("activity-alias",
                sattr("name", ".Alias"),
                sattr("targetActivity", ".MainActivity")));
        app.children.add(el("service",
                sattr("name", "com.example.game.Svc"),
                sattr("process", ":svc"),
                sattr("permission", "com.example.game.permission.C2D")));
        app.children.add(el("receiver",
                sattr("name", "BootReceiver"),
                sattr("taskAffinity", ""),
                sattr("process", "")));
        app.children.add(el("provider",
                sattr("name", ".MyProvider"),
                sattr("authorities", "com.example.game.provider;com.example.game.fileprovider;com.facebook.app.FacebookContentProvider123"),
                sattr("readPermission", "com.example.game.permission.C2D"),
                sattr("writePermission", "com.example.game.permission.OTHER")));
        root.children.add(app);
        root.children.add(el("instrumentation",
                sattr("name", ".TestRunner"),
                sattr("targetPackage", "com.example.game")));

        Axml.Document doc = new Axml.Document(root);
        Axml.Document fixture = Axml.parse(AxmlTest.fixtureManifest());
        doc.namespaces.addAll(fixture.namespaces);
        return doc;
    }

    private static List<Axml.Element> childrenNamed(Axml.Element parent, String tag) {
        return new ArrayList<>(parent.findChildren(tag));
    }

    @Test
    public void patchRealManifest() throws Exception {
        Axml.Document doc = Axml.parse(AxmlTest.fixtureManifest());
        ManifestPatcher.ManifestInfo info = ManifestPatcher.describe(doc);
        assertEquals("com.gamepresence", info.packageName);
        assertEquals("0.4", info.versionName);
        assertEquals("4", info.versionCode);
        assertFalse(ManifestPatcher.hasBootstrapProvider(doc));

        String newPackage = "com.gamepresence.surfloader";
        String authority = newPackage + ".bootstrap";
        ManifestPatcher.Report report = ManifestPatcher.patch(
                doc, newPackage, BOOTSTRAP, authority, true, true);
        assertTrue(report.packageRenamed);
        assertTrue(report.providerAdded);
        assertEquals("com.gamepresence", report.oldPackage);
        assertEquals(newPackage, doc.root.getString("package", ""));

        Axml.Element app = doc.root.first("application");
        assertEquals("true", app.getString("extractNativeLibs"));
        Object first = app.children.get(0);
        assertTrue(first instanceof Axml.Element);
        Axml.Element provider = (Axml.Element) first;
        assertEquals("provider", provider.name);
        assertEquals(BOOTSTRAP, provider.getString("name"));
        assertEquals(authority, provider.getString("authorities"));
        assertEquals("false", provider.getString("exported"));
        assertEquals(Axml.TYPE_INT_BOOLEAN, provider.getAttr("exported").valueType);
        // Absolute component names from the stock manifest stay untouched.
        assertEquals("com.gamepresence.App", app.getString("name"));
        assertEquals("com.gamepresence.MainActivity",
                app.findChildren("activity").get(0).getString("name"));
        // Unrelated <queries><package> entries stay untouched.
        assertEquals("com.discord",
                doc.root.first("queries").findChildren("package").get(0).getString("name"));

        // Serialized output reparses cleanly and patching again is idempotent.
        Axml.Document reparsed = Axml.parse(Axml.serialize(doc));
        assertTrue(ManifestPatcher.hasBootstrapProvider(reparsed));
        ManifestPatcher.Report again = ManifestPatcher.patch(
                reparsed, newPackage, BOOTSTRAP, authority, true, true);
        assertFalse(again.providerAdded);
        assertFalse(again.packageRenamed);
        List<Axml.Element> bootstrapProviders = new ArrayList<>();
        for (Axml.Element p : reparsed.root.first("application").findChildren("provider")) {
            if (BOOTSTRAP.equals(p.getString("name"))) {
                bootstrapProviders.add(p);
            }
        }
        assertEquals(1, bootstrapProviders.size());
    }

    @Test
    public void renamePackageScopedIdentifiers() throws Exception {
        Axml.Document doc = renameDocument();
        String newPackage = "com.example.game.surfloader";
        ManifestPatcher.Report report = ManifestPatcher.patch(
                doc, newPackage, BOOTSTRAP, newPackage + ".bootstrap", true, true);
        assertTrue(report.packageRenamed);
        assertTrue(report.providerAdded);
        assertEquals(2, report.renamedPermissions);
        assertEquals(1, report.renamedAuthorities);
        assertTrue(report.rewrittenComponents >= 9);

        Axml.Document out = Axml.parse(Axml.serialize(doc));
        Axml.Element root = out.root;
        assertEquals(newPackage, root.getString("package", ""));

        List<Axml.Element> permissions = root.findAll("permission");
        List<String> permissionNames = Arrays.asList(
                permissions.get(0).getString("name"), permissions.get(1).getString("name"));
        assertTrue(permissionNames.contains(newPackage + ".permission.C2D"));
        assertTrue(permissionNames.contains(newPackage + ".permission.OTHER"));

        List<Axml.Element> uses = root.findChildren("uses-permission");
        assertEquals(newPackage + ".permission.C2D", uses.get(0).getString("name"));
        assertEquals("android.permission.INTERNET", uses.get(1).getString("name"));

        List<Axml.Element> queryPackages = root.first("queries").findChildren("package");
        assertEquals(newPackage, queryPackages.get(0).getString("name"));
        assertEquals("com.other.app", queryPackages.get(1).getString("name"));

        Axml.Element app = root.first("application");
        assertEquals("com.example.game.GameApp", app.getString("name"));
        assertEquals("com.example.game.BackupAgent", app.getString("backupAgent"));
        assertEquals("com.example.game.Factory", app.getString("appComponentFactory"));
        assertEquals("com.example.game.Manage", app.getString("manageSpaceActivity"));
        assertEquals(newPackage + ":game", app.getString("process"));
        assertEquals(newPackage, app.getString("taskAffinity"));
        assertEquals("true", app.getString("extractNativeLibs"));

        Axml.Element activity = app.findChildren("activity").get(0);
        assertEquals("com.example.game.MainActivity", activity.getString("name"));
        assertEquals("com.example.game.ParentActivity", activity.getString("parentActivityName"));
        assertEquals(":inner", activity.getString("taskAffinity"));

        Axml.Element alias = app.findChildren("activity-alias").get(0);
        assertEquals("com.example.game.Alias", alias.getString("name"));
        assertEquals("com.example.game.MainActivity", alias.getString("targetActivity"));

        Axml.Element service = app.findChildren("service").get(0);
        assertEquals("com.example.game.Svc", service.getString("name"));
        assertEquals(":svc", service.getString("process"));
        assertEquals(newPackage + ".permission.C2D", service.getString("permission"));

        Axml.Element receiver = app.findChildren("receiver").get(0);
        assertEquals("com.example.game.BootReceiver", receiver.getString("name"));
        assertEquals("", receiver.getString("taskAffinity"));
        assertEquals("", receiver.getString("process"));

        Axml.Element provider = null;
        for (Axml.Element p : app.findChildren("provider")) {
            if (!BOOTSTRAP.equals(p.getString("name"))) {
                provider = p;
            }
        }
        assertNotNull(provider);
        assertEquals("com.example.game.MyProvider", provider.getString("name"));
        assertEquals(newPackage + ".provider;" + newPackage + ".fileprovider;" + newPackage + ".com.facebook.app.FacebookContentProvider123",
                provider.getString("authorities"));
        assertEquals(newPackage + ".permission.C2D", provider.getString("readPermission"));
        assertEquals(newPackage + ".permission.OTHER", provider.getString("writePermission"));

        Axml.Element bootstrap = app.findChildren("provider").get(0);
        assertEquals(BOOTSTRAP, bootstrap.getString("name"));
        assertEquals(newPackage + ".bootstrap", bootstrap.getString("authorities"));

        Axml.Element instrumentation = root.first("instrumentation");
        assertEquals("com.example.game.TestRunner", instrumentation.getString("name"));
        assertEquals(newPackage, instrumentation.getString("targetPackage"));
    }

    @Test
    public void samePackageKeepsIdentifiers() throws Exception {
        Axml.Document doc = renameDocument();
        String beforePermission = doc.root.findChildren("permission").get(0).getString("name");
        ManifestPatcher.Report report = ManifestPatcher.patch(
                doc, "com.example.game", BOOTSTRAP, "com.example.game.bootstrap", true, true);
        assertFalse(report.packageRenamed);
        assertEquals(0, report.renamedPermissions);
        assertEquals(0, report.rewrittenComponents);
        assertEquals(".GameApp", doc.root.first("application").getString("name"));
        assertEquals(beforePermission, doc.root.findChildren("permission").get(0).getString("name"));
    }

    @Test
    public void missingApplicationOrPackageErrors() throws Exception {
        Axml.Element root = el("manifest", sattr("package", "com.example.x", ""));
        try {
            ManifestPatcher.patch(new Axml.Document(root), "com.example.y", BOOTSTRAP, "a.b", true, true);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().contains("application"));
        }
        Axml.Element root2 = el("manifest");
        root2.children.add(el("application"));
        try {
            ManifestPatcher.patch(new Axml.Document(root2), "com.example.y", BOOTSTRAP, "a.b", true, true);
            fail("expected PatchException");
        } catch (PatchException expected) {
            assertTrue(expected.getMessage().contains("package"));
        }
    }

    @Test
    public void helpers() {
        assertEquals("com.x.Foo", ManifestPatcher.qualifyClassName(".Foo", "com.x"));
        assertEquals("com.x.Foo", ManifestPatcher.qualifyClassName("Foo", "com.x"));
        assertEquals("com.other.Bar", ManifestPatcher.qualifyClassName("com.other.Bar", "com.x"));
        assertEquals("com.x.sub.p.A;com.x.sub.file",
                ManifestPatcher.renameAuthorities("com.x.p.A ; com.x.file", "com.x", "com.x.sub"));
        assertEquals("com.x.sub:game", ManifestPatcher.renameProcess("com.x:game", "com.x", "com.x.sub"));
        assertEquals(":remote", ManifestPatcher.renameProcess(":remote", "com.x", "com.x.sub"));
        assertEquals("com.other", ManifestPatcher.renameProcess("com.other", "com.x", "com.x.sub"));
        assertEquals("", ManifestPatcher.renameProcess("", "com.x", "com.x.sub"));
        assertEquals("com.x.sub.com.other.p", ManifestPatcher.renameAuthorities("com.other.p", "com.x", "com.x.sub"));
        assertEquals("", ManifestPatcher.renameAuthorities("", "com.x", "com.x.sub"));
        assertEquals("", ManifestPatcher.renamePackageSymbol("", "com.x", "com.x.sub"));
        assertEquals(":private", ManifestPatcher.renamePackageSymbol(":private", "com.x", "com.x.sub"));
        assertEquals("com.x.sub.com.other.p", ManifestPatcher.renamePackageSymbol("com.other.p", "com.x", "com.x.sub"));
    }
}

package dev.surfloader.manager.patcher;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Manifest transformations for a patched SurfLoader APK. Mirrors
 * patcher/manifest.py.
 */
public final class ManifestPatcher {
    public static final String BOOTSTRAP_CLASS = "dev.surfloader.bootstrap.BootstrapProvider";

    private static final String[] COMPONENT_TAGS = {
            "application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation"
    };
    private static final String[] PERMISSION_DECLARATION_TAGS = {"permission", "permission-group", "permission-tree"};
    private static final String[] PERMISSION_REFERENCE_ATTRS = {"permission", "readPermission", "writePermission"};

    private ManifestPatcher() {
    }

    public static final class Report {
        public String oldPackage;
        public String newPackage;
        public boolean packageRenamed;
        public boolean providerAdded;
        public int renamedPermissions;
        public int renamedAuthorities;
        public int rewrittenComponents;
        public final List<String> rewriteDetails = new ArrayList<>();
    }

    public static final class ManifestInfo {
        public String packageName;
        public String versionName;
        public String versionCode;
    }

    public static ManifestInfo describe(Axml.Document doc) {
        ManifestInfo info = new ManifestInfo();
        info.packageName = stockPackage(doc);
        info.versionName = doc.root.getString("versionName");
        info.versionCode = doc.root.getString("versionCode");
        return info;
    }

    public static String stockPackage(Axml.Document doc) {
        String pkg = doc.root.getString("package", "");
        if (pkg == null || pkg.isEmpty()) {
            pkg = doc.root.getString("package");
        }
        return pkg;
    }

    public static boolean hasBootstrapProvider(Axml.Document doc) {
        Axml.Element app = doc.root.first("application");
        if (app == null) {
            return false;
        }
        for (Axml.Element provider : app.findAll("provider")) {
            if (BOOTSTRAP_CLASS.equals(provider.getString("name"))) {
                return true;
            }
        }
        return false;
    }

    public static Report patch(
            Axml.Document doc,
            String newPackage,
            String providerClass,
            String providerAuthority,
            boolean addBootstrap,
            boolean forceExtractNativeLibs) throws PatchException {
        Axml.Element root = doc.root;
        if (!"manifest".equals(root.name)) {
            throw new PatchException("AXML root is <" + root.name + ">, expected <manifest>");
        }
        String oldPackage = stockPackage(doc);
        if (oldPackage == null || oldPackage.isEmpty()) {
            throw new PatchException("manifest has no package attribute");
        }

        Report report = new Report();
        report.oldPackage = oldPackage;
        report.newPackage = newPackage;
        report.packageRenamed = !newPackage.equals(oldPackage);

        List<Axml.Element> applications = root.findAll("application");
        if (applications.isEmpty()) {
            throw new PatchException("manifest has no <application> element");
        }
        if (applications.size() > 1) {
            throw new PatchException("manifest has multiple <application> elements");
        }
        Axml.Element app = applications.get(0);

        if (report.packageRenamed) {
            renamePackageScopedIdentifiers(root, oldPackage, newPackage, report);
            root.setAttr(new Axml.Attr("", "package", null, Axml.TYPE_STRING, 0, newPackage));
        }

        if (forceExtractNativeLibs) {
            app.setAttr(Axml.Attr.bool("extractNativeLibs", true));
        }

        if (addBootstrap && !hasBootstrapProvider(doc)) {
            Axml.Element provider = new Axml.Element("", "provider");
            provider.setAttr(Axml.Attr.string("name", providerClass));
            provider.setAttr(Axml.Attr.string("authorities", providerAuthority));
            provider.setAttr(Axml.Attr.bool("exported", false));
            app.children.add(0, provider);
            report.providerAdded = true;
        }
        return report;
    }

    private static void renamePackageScopedIdentifiers(
            Axml.Element root, String oldPackage, String newPackage, Report report) {
        // 1. Permissions declared by the app must be renamed or installing next
        //    to the stock app fails with INSTALL_FAILED_DUPLICATE_PERMISSION.
        Map<String, String> permissionMap = new LinkedHashMap<>();
        for (String tag : PERMISSION_DECLARATION_TAGS) {
            for (Axml.Element element : root.findAll(tag)) {
                String oldName = element.getString("name");
                if (oldName != null && !oldName.isEmpty()) {
                    permissionMap.put(oldName, renamePackageSymbol(oldName, oldPackage, newPackage));
                }
            }
        }
        report.renamedPermissions = permissionMap.size();

        visit(root, oldPackage, newPackage, permissionMap, report);
    }

    private static void visit(
            Axml.Element element,
            String oldPackage,
            String newPackage,
            Map<String, String> permissionMap,
            Report report) {
        String name = element.name;

        // Component class names relative to the manifest package must be
        // expanded before the package changes.
        if (isComponentTag(name)) {
            rewrite(element, "name", value -> qualifyClassName(value, oldPackage), report, true);
            if ("activity".equals(name)) {
                rewrite(element, "parentActivityName", value -> qualifyClassName(value, oldPackage), report, true);
            } else if ("activity-alias".equals(name)) {
                rewrite(element, "targetActivity", value -> qualifyClassName(value, oldPackage), report, true);
            } else if ("application".equals(name)) {
                rewrite(element, "backupAgent", value -> qualifyClassName(value, oldPackage), report, true);
                rewrite(element, "appComponentFactory", value -> qualifyClassName(value, oldPackage), report, true);
                rewrite(element, "manageSpaceActivity", value -> qualifyClassName(value, oldPackage), report, true);
            }
        }

        if ("instrumentation".equals(name)) {
            String changed = rewrite(element, "targetPackage",
                    value -> oldPackage.equals(value) ? newPackage : value, report, false);
            if (changed != null) {
                report.rewriteDetails.add(changed);
            }
        }

        // <queries><package android:name="..."/></queries> may reference self.
        if ("package".equals(name)) {
            String changed = rewrite(element, "name",
                    value -> oldPackage.equals(value) ? newPackage : value, report, false);
            if (changed != null) {
                report.rewriteDetails.add(changed);
            }
        }

        if (isPermissionDeclarationTag(name)) {
            String changed = rewrite(element, "name", value -> permissionMap.getOrDefault(value, value), report, false);
            if (changed != null) {
                report.rewriteDetails.add(changed);
            }
        }

        // Permission references (provider/application/component permission attrs
        // and <uses-permission android:name>).
        for (Axml.Attr attr : element.attributes) {
            if (!Axml.ANDROID_NS.equals(attr.namespace)) {
                continue;
            }
            boolean isReference = false;
            if (name.startsWith("uses-permission") && "name".equals(attr.name)) {
                isReference = true;
            } else {
                for (String ref : PERMISSION_REFERENCE_ATTRS) {
                    if (ref.equals(attr.name)) {
                        isReference = true;
                        break;
                    }
                }
            }
            if (isReference && attr.valueType == Axml.TYPE_STRING) {
                String value = attr.asString();
                String mapped = value != null ? permissionMap.get(value) : null;
                if (mapped != null) {
                    attr.setString(mapped);
                }
            }
        }

        // Provider authorities.
        if ("provider".equals(name)) {
            Axml.Attr attr = element.getAttr("authorities");
            if (attr != null && attr.valueType == Axml.TYPE_STRING) {
                String oldValue = attr.asString();
                if (oldValue != null) {
                    String newValue = renameAuthorities(oldValue, oldPackage, newPackage);
                    if (!newValue.equals(oldValue)) {
                        attr.setString(newValue);
                        report.renamedAuthorities++;
                    }
                }
            }
        }

        // Task affinity and process names.
        String changed = rewrite(element, "taskAffinity",
                value -> renamePackageSymbol(value, oldPackage, newPackage), report, false);
        if (changed != null) {
            report.rewriteDetails.add(changed);
        }
        changed = rewrite(element, "process", value -> renameProcess(value, oldPackage, newPackage), report, false);
        if (changed != null) {
            report.rewriteDetails.add(changed);
        }

        for (Object child : element.children) {
            if (child instanceof Axml.Element) {
                visit((Axml.Element) child, oldPackage, newPackage, permissionMap, report);
            }
        }
    }

    private static String rewrite(
            Axml.Element element,
            String attrName,
            UnaryOperator<String> transform,
            Report report,
            boolean countAsComponent) {
        Axml.Attr attr = element.getAttr(attrName);
        if (attr == null || attr.valueType != Axml.TYPE_STRING) {
            return null;
        }
        String oldValue = attr.valueString != null ? attr.valueString : attr.rawValue;
        if (oldValue == null) {
            return null;
        }
        String newValue = transform.apply(oldValue);
        if (newValue == null || newValue.equals(oldValue)) {
            return null;
        }
        attr.setString(newValue);
        if (countAsComponent) {
            report.rewrittenComponents++;
        }
        return element.name + " " + oldValue + " -> " + newValue;
    }

    private static boolean isComponentTag(String name) {
        for (String tag : COMPONENT_TAGS) {
            if (tag.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPermissionDeclarationTag(String name) {
        for (String tag : PERMISSION_DECLARATION_TAGS) {
            if (tag.equals(name)) {
                return true;
            }
        }
        return false;
    }

    static String qualifyClassName(String name, String packageName) {
        if (name.startsWith(".")) {
            return packageName + name;
        }
        if (!name.contains(".")) {
            return packageName + "." + name;
        }
        return name;
    }

    static String renamePackageSymbol(String value, String oldPackage, String newPackage) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        // Preserve colon-prefixed private names. Other non-empty values are
        // prefixed with the new package so global identifiers such as provider
        // authorities stay unique when both apps are installed.
        if (value.startsWith(":")) {
            return value;
        }
        if (value.equals(oldPackage)) {
            return newPackage;
        }
        if (value.startsWith(oldPackage + ".")) {
            return newPackage + value.substring(oldPackage.length());
        }
        return newPackage + "." + value;
    }

    public static String renameAuthorities(String value, String oldPackage, String newPackage) {
        String[] parts = value.split(";");
        StringBuilder out = new StringBuilder();
        for (String raw : parts) {
            String part = raw.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(';');
            }
            out.append(renamePackageSymbol(part, oldPackage, newPackage));
        }
        return out.toString();
    }

    static String renameProcess(String value, String oldPackage, String newPackage) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        if (value.startsWith(":")) {
            return value;
        }
        if (value.equals(oldPackage) || value.startsWith(oldPackage + ":")) {
            return newPackage + value.substring(oldPackage.length());
        }
        return value;
    }
}

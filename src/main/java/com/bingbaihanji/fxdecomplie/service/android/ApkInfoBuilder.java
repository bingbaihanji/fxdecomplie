package com.bingbaihanji.fxdecomplie.service.android;

import com.bingbaihanji.fxdecomplie.model.android.ApkComponent;
import com.bingbaihanji.fxdecomplie.model.android.ApkInfo;
import com.bingbaihanji.fxdecomplie.model.android.DexInfo;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

/**
 * 解码后的 AndroidManifest 解析与 APK 摘要构建.
 *
 * @author bingbaihanji
 */
public final class ApkInfoBuilder {

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    private ApkInfoBuilder() {
        throw new AssertionError("utility class");
    }

    public static ApkInfo build(String manifestXml, int classCount,
                                List<DexInfo> dexInfos,
                                List<String> duplicateClasses,
                                List<String> warnings) {
        List<String> safeWarnings = new ArrayList<>(
                warnings == null ? List.of() : warnings);
        List<DexInfo> safeDex = dexInfos == null ? List.of() : dexInfos;
        List<String> safeDuplicates = duplicateClasses == null
                ? List.of() : duplicateClasses;
        if (manifestXml == null || manifestXml.isBlank()) {
            safeWarnings.add("AndroidManifest.xml 不可用");
            return empty(safeDex, classCount, safeDuplicates, safeWarnings);
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(new InputSource(new StringReader(manifestXml)));
            Element manifest = document.getDocumentElement();
            String packageName = manifest.getAttribute("package");
            String versionName = androidAttr(manifest, "versionName");
            long versionCode = parseLong(androidAttr(manifest, "versionCode"));
            Element usesSdk = first(document, "uses-sdk");
            Integer minSdk = parseInteger(androidAttr(usesSdk, "minSdkVersion"));
            Integer targetSdk = parseInteger(androidAttr(usesSdk, "targetSdkVersion"));
            Integer compileSdk = parseInteger(androidAttr(manifest, "compileSdkVersion"));
            if (compileSdk == null) {
                compileSdk = parseInteger(androidAttr(usesSdk, "compileSdkVersion"));
            }
            Element application = first(document, "application");
            String applicationClass = resolveComponent(packageName,
                    androidAttr(application, "name"));
            String applicationLabel = androidAttr(application, "label");
            String mainActivity = findMainActivity(document, packageName);
            List<String> permissions = new ArrayList<>();
            for (Element element : elements(document, "uses-permission")) {
                addIfPresent(permissions, androidAttr(element, "name"));
            }
            for (Element element : elements(document, "uses-permission-sdk-23")) {
                addIfPresent(permissions, androidAttr(element, "name"));
            }
            List<ApkComponent> components = new ArrayList<>();
            addComponents(document, packageName, "activity",
                    ApkComponent.ComponentType.ACTIVITY, components);
            addComponents(document, packageName, "activity-alias",
                    ApkComponent.ComponentType.ACTIVITY_ALIAS, components);
            addComponents(document, packageName, "service",
                    ApkComponent.ComponentType.SERVICE, components);
            addComponents(document, packageName, "receiver",
                    ApkComponent.ComponentType.RECEIVER, components);
            addComponents(document, packageName, "provider",
                    ApkComponent.ComponentType.PROVIDER, components);
            return new ApkInfo(packageName, versionName, versionCode,
                    minSdk, targetSdk, compileSdk, applicationLabel, applicationClass,
                    mainActivity, permissions, components, safeDex, classCount,
                    safeDuplicates, safeWarnings);
        } catch (Exception e) {
            safeWarnings.add("AndroidManifest.xml 解析失败: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return empty(safeDex, classCount, safeDuplicates, safeWarnings);
        }
    }

    private static ApkInfo empty(List<DexInfo> dexInfos, int classCount,
                                 List<String> duplicateClasses, List<String> warnings) {
        return new ApkInfo("", "", 0, null, null, null, "", "", "",
                List.of(), List.of(), dexInfos, classCount, duplicateClasses, warnings);
    }

    private static void addComponents(Document document, String packageName, String tag,
                                      ApkComponent.ComponentType type,
                                      List<ApkComponent> target) {
        for (Element element : elements(document, tag)) {
            String rawName = androidAttr(element, "name");
            if (type == ApkComponent.ComponentType.ACTIVITY_ALIAS) {
                String targetActivity = androidAttr(element, "targetActivity");
                if (!targetActivity.isBlank()) {
                    rawName = targetActivity;
                }
            }
            String name = resolveComponent(packageName, rawName);
            if (name.isBlank()) {
                continue;
            }
            boolean exported = parseBoolean(androidAttr(element, "exported"), false);
            boolean enabled = parseBoolean(androidAttr(element, "enabled"), true);
            target.add(new ApkComponent(type, name, exported, enabled));
        }
    }

    private static String findMainActivity(Document document, String packageName) {
        for (String tag : List.of("activity", "activity-alias")) {
            for (Element element : elements(document, tag)) {
                if (!hasMainLauncher(element)) {
                    continue;
                }
                String name = androidAttr(element, "name");
                if ("activity-alias".equals(tag)) {
                    String target = androidAttr(element, "targetActivity");
                    if (!target.isBlank()) {
                        name = target;
                    }
                }
                String resolved = resolveComponent(packageName, name);
                if (!resolved.isBlank()) {
                    return resolved;
                }
            }
        }
        return "";
    }

    private static boolean hasMainLauncher(Element element) {
        for (Element filter : directChildren(element, "intent-filter")) {
            boolean main = false;
            boolean launcher = false;
            for (Element action : directChildren(filter, "action")) {
                if ("android.intent.action.MAIN".equals(androidAttr(action, "name"))) {
                    main = true;
                }
            }
            for (Element category : directChildren(filter, "category")) {
                if ("android.intent.category.LAUNCHER".equals(androidAttr(category, "name"))) {
                    launcher = true;
                }
            }
            if (main && launcher) {
                return true;
            }
        }
        return false;
    }

    private static List<Element> elements(Document document, String tag) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = document.getElementsByTagName(tag);
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element element) {
                result.add(element);
            }
        }
        return result;
    }

    private static List<Element> directChildren(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element child && tag.equals(child.getTagName())) {
                result.add(child);
            }
        }
        return result;
    }

    private static Element first(Document document, String tag) {
        NodeList nodes = document.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private static String androidAttr(Element element, String name) {
        if (element == null) {
            return "";
        }
        String value = element.getAttributeNS(ANDROID_NS, name);
        if (value == null || value.isBlank()) {
            value = element.getAttribute("android:" + name);
        }
        return value == null ? "" : value;
    }

    private static String resolveComponent(String packageName, String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        if (name.startsWith(".")) {
            return packageName + name;
        }
        if (!name.contains(".")) {
            return packageName + "." + name;
        }
        return name;
    }

    private static void addIfPresent(List<String> target, String value) {
        if (value != null && !value.isBlank() && !target.contains(value)) {
            target.add(value);
        }
    }

    private static boolean parseBoolean(String value, boolean defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value);
    }

    private static Integer parseInteger(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}

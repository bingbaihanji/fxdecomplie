package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.model.android.ApkInfo;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;

import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** 对解码后的 XML 建立 UTF-16 位置索引. 不对普通字符串, 权限名或注释做类名猜测. */
public final class AndroidXmlLinks {
    private static final Set<String> COMPONENTS = Set.of("application", "activity", "service", "receiver",
            "provider", "instrumentation");
    private static final Pattern TAG = Pattern.compile("</?([^\\s/<>]+)");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\s+([^\\s=/>]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private final NavigableMap<Integer, Link> links = new TreeMap<>();

    private record Link(int end, FileTreeNode target) { }

    private AndroidXmlLinks() {
    }

    /** 只接受 APK 内确实存在的二进制类名, 不猜测同名类或别名. */
    public static FileTreeNode findClass(Workspace workspace, String name) {
        if (workspace.isClosed() || name == null || name.isBlank() || name.contains("/") || name.contains("\\")) {
            return null;
        }
        String path = name.replace('.', '/') + ".class";
        FileTreeNode node = workspace.findNodeByPath(path);
        return node != null && node.isClassFile() && path.equals(node.getFullPath()) ? node : null;
    }

    /** 在读取资源的后台线程中扫描一次. 只索引清单, 布局和导航图. */
    public static AndroidXmlLinks build(Workspace workspace, String path, String text) {
        var result = new AndroidXmlLinks();
        boolean manifest = "AndroidManifest.xml".equals(path);
        if (workspace.kind() != WorkspaceKind.APK || text == null || !manifest
                && !AndroidResourceService.hasFileType(workspace, path, "layout")
                && !AndroidResourceService.hasFileType(workspace, path, "navigation")
                && !path.matches("res/(layout|navigation)(-[^/]+)?/[^/]+\\.xml")) {
            return result;
        }
        String pkg = workspace.androidInfo().map(ApkInfo::packageName).orElse("");
        var tag = TAG.matcher(text);
        var attr = ATTRIBUTE.matcher(text);
        int cursor = 0;
        while ((cursor = text.indexOf('<', cursor)) >= 0 && !workspace.isClosed()) {
            String skip = text.startsWith("<!--", cursor) ? "-->" : text.startsWith("<![CDATA[", cursor) ? "]]>"
                    : text.startsWith("<?", cursor) ? "?>" : null;
            if (skip != null) {
                int end = text.indexOf(skip, cursor + 2);
                if (end < 0) {
                    break;
                }
                cursor = end + skip.length();
                continue;
            }
            if (!tag.region(cursor, text.length()).lookingAt() || text.startsWith("<!", cursor)) {
                break;
            }
            String element = tag.group(1);
            cursor = tag.end();
            if (!manifest && element.contains(".")) {
                result.put(workspace, element, tag.start(1), cursor);
            }
            int aliasStart = -1;
            int aliasEnd = -1;
            String target = null;
            while (attr.region(cursor, text.length()).lookingAt()) {
                cursor = attr.end();
                String key = attr.group(1);
                int value = attr.start(2) < 0 ? 3 : 2;
                String name = attr.group(value);
                if (name.isBlank() || name.startsWith("@") || name.startsWith("?")) {
                    continue;
                }
                if (manifest && element.equals("activity-alias")) {
                    if (key.equals("android:name")) {
                        aliasStart = attr.start(value);
                        aliasEnd = attr.end(value);
                    } else if (key.equals("android:targetActivity")) {
                        target = ApkInfoBuilder.resolveComponent(pkg, name);
                        result.put(workspace, target, attr.start(value), attr.end(value));
                    }
                } else if (classAttribute(manifest, element, key)) {
                    result.put(workspace, ApkInfoBuilder.resolveComponent(pkg, name), attr.start(value), attr.end(value));
                }
            }
            if (aliasStart >= 0 && target != null) {
                result.put(workspace, target, aliasStart, aliasEnd);
            }
        }
        return result;
    }

    private static boolean classAttribute(boolean manifest, String element, String key) {
        if (manifest) {
            return key.equals("android:name") && COMPONENTS.contains(element)
                    || key.equals("android:parentActivityName") && element.equals("activity");
        }
        return switch (element) {
            case "view" -> key.equals("class");
            case "fragment", "androidx.fragment.app.FragmentContainerView" ->
                    key.equals("class") || key.equals("android:name");
            case "activity", "dialog" -> key.equals("android:name");
            default -> false;
        };
    }

    private void put(Workspace workspace, String name, int start, int end) {
        FileTreeNode node = findClass(workspace, name);
        if (node != null) {
            links.put(start, new Link(end, node));
        }
    }

    /** 普通文本不拦截编辑器快捷键. */
    public boolean isEmpty() {
        return links.isEmpty();
    }

    /** 点击结束引号或其他属性时不能复用前一个组件的目标. */
    public FileTreeNode at(int offset) {
        var match = links.floorEntry(offset);
        return match != null && offset < match.getValue().end() ? match.getValue().target() : null;
    }
}

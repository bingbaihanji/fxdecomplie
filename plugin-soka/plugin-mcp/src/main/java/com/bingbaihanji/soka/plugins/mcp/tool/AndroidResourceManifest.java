package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.android.ApkComponent;
import com.bingbaihanji.soka.service.android.AndroidXmlLinks;
import com.bingbaihanji.soka.service.android.ApkLimits;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

/** 从工作区已解码的清单和组件摘要查询, 不依赖资源表. */
final class AndroidResourceManifest extends DefaultHandler {
    // 单个元素的属性预览上限.
    private static final int MAX_ATTRIBUTES = 32;
    // 分组名称映射到实际清单标签, 也允许直接指定标签名.
    private static final Map<String, Set<String>> SECTIONS = Map.of(
            "sdk", Set.of("uses-sdk"),
            "permissions", Set.of("permission", "permission-group", "permission-tree", "uses-permission",
                    "uses-permission-sdk-23", "uses-permission-sdk-m"),
            "features", Set.of("uses-feature", "feature-group"),
            "components", Set.of("activity", "activity-alias", "service", "receiver", "provider"),
            "metadata", Set.of("meta-data"),
            "intent-filters", Set.of("intent-filter"));

    // 每次解析独占一个处理器, 不保留文档树.
    private final AndroidResourcePage page;
    private final Set<String> tags;
    // 匹配子树的起始深度, 0 表示当前不在选区.
    private int selectedDepth;
    private int depth;
    // 解码后 XML 的行号来源.
    private Locator locator;

    // 将全部清单视为从根元素开始的选区.
    private AndroidResourceManifest(AndroidResourcePage page, String section) {
        this.page = page;
        tags = SECTIONS.getOrDefault(section, Set.of("all".equals(section) ? "manifest" : section));
    }

    // 只读工作区节点, 不按外部路径重新打开 APK.
    static void manifest(AndroidResourcePage page) throws IOException {
        String section = McpArgs.optionalString(page.args, "section", "all");
        if (!section.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new McpToolException("INVALID_ARGUMENT", "Invalid manifest section", Map.of());
        }
        page.data.put("section", section);
        var node = page.workspace.findNodeByPath("AndroidManifest.xml");
        byte[] bytes = node == null ? null : node.readBytes();
        if (bytes == null || bytes.length == 0 || bytes.length > ApkLimits.MAX_RESOURCE_BYTES
                || (!node.isTextFile() && bytes[0] == 3)) {
            throw new McpToolException("NO_ANDROID_MANIFEST", "Decoded AndroidManifest.xml is unavailable", Map.of());
        }
        // 禁止 DTD, 外部实体和外部模式. 安全选项不可用时不降级解析.
        try {
            var factory = SAXParserFactory.newDefaultNSInstance();
            factory.setXIncludeAware(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            var parser = factory.newSAXParser();
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            String xml = new String(bytes, StandardCharsets.UTF_8);
            var input = new InputSource(new StringReader(xml.startsWith("\uFEFF") ? xml.substring(1) : xml));
            parser.parse(input, new AndroidResourceManifest(page, section));
        } catch (ParserConfigurationException | SAXException e) {
            var error = new McpToolException("INVALID_ANDROID_MANIFEST", "Cannot safely parse manifest XML", Map.of());
            error.initCause(e);
            throw error;
        }
    }

    /** 记录解码文本中的元素行号. */
    @Override
    public void setDocumentLocator(Locator locator) {
        this.locator = locator;
    }

    /** 按文档顺序输出选区内的标签和属性, 避免嵌套选区重复输出. */
    @Override
    public void startElement(String uri, String localName, String name, Attributes attributes) throws SAXException {
        if (++depth == 1 && !"manifest".equals(name)) {
            throw new SAXException("Expected manifest root");
        }
        if (selectedDepth == 0) {
            if (!tags.contains(name)) {
                return;
            }
            selectedDepth = depth;
        }
        var row = page.row();
        if (row == null) {
            return;
        }
        row.put("tag", page.text(name));
        row.put("depth", depth - 1);
        if (locator != null) {
            row.put("line", locator.getLineNumber());
        }
        var values = new LinkedHashMap<String, String>();
        for (int i = 0; i < Math.min(attributes.getLength(), MAX_ATTRIBUTES); i++) {
            values.put(page.text(attributes.getQName(i)), page.text(attributes.getValue(i)));
        }
        row.put("attributes", values);
        if (attributes.getLength() > MAX_ATTRIBUTES) {
            row.put("attributesTotal", attributes.getLength());
            page.data.put("truncated", true);
        }
    }

    /** 退出选区后继续查找下一个同类元素. */
    @Override
    public void endElement(String uri, String localName, String name) {
        if (depth-- == selectedDepth) {
            selectedDepth = 0;
        }
    }

    // 与 get_android_info 一致, 别名的声明名和实际跳转类分开返回.
    static void components(AndroidResourcePage page) {
        var info = page.workspace.androidInfo().orElseThrow(() ->
                new McpToolException("NO_ANDROID_INFO", "APK info is unavailable", Map.of()));
        String type = McpArgs.optionalString(page.args, "type", "").toLowerCase(Locale.ROOT).replace('_', '-');
        if (!type.isEmpty() && !SECTIONS.get("components").contains(type)) {
            throw new McpToolException("INVALID_ARGUMENT", "Unknown component type", Map.of());
        }
        String query = McpArgs.optionalString(page.args, "query", "").toLowerCase(Locale.ROOT);
        Boolean exported = flag(page, "exported");
        Boolean enabled = flag(page, "enabled");
        for (ApkComponent component : info.components()) {
            if ((!type.isEmpty() && !component.type().name().equalsIgnoreCase(type.replace('-', '_')))
                    || (exported != null && exported != component.exported())
                    || (enabled != null && enabled != component.enabled())
                    || (!component.name().toLowerCase(Locale.ROOT).contains(query)
                    && !component.declaredName().toLowerCase(Locale.ROOT).contains(query))) {
                continue;
            }
            var row = page.row();
            if (row != null) {
                row.put("type", component.type().name());
                row.put("name", page.text(component.name()));
                row.put("declaredName", page.text(component.declaredName()));
                row.put("exported", component.exported());
                row.put("enabled", component.enabled());
                var target = AndroidXmlLinks.findClass(page.workspace, component.name());
                if (target != null) {
                    row.put("classPath", page.text(target.getFullPath()));
                }
            }
        }
    }

    // 未传布尔条件时不筛选, 避免把非布尔值误当作 false.
    private static Boolean flag(AndroidResourcePage page, String key) {
        Object value = page.args.get(key);
        if (value != null && !(value instanceof Boolean)) {
            throw new McpToolException("INVALID_ARGUMENT", key + " must be boolean", Map.of());
        }
        return (Boolean) value;
    }
}

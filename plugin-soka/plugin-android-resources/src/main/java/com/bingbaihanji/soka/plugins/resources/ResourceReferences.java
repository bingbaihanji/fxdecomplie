package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.ApkLimits;
import com.bingbaihanji.soka.service.android.AndroidXmlService;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import com.reandroid.arsc.value.ValueType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 按编号索引逻辑引用. Java 和 Smali 共用同一条原始指令记录. */
final class ResourceReferences {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceReferences.class);
    // 不允许大包无限积累引用. 超限时拒绝发布不完整索引.
    private static final int LIMIT = 500_000;
    // 从格式化后的标签中恢复各属性的起始行, 不能使用 StAX 返回的标签结束行.
    private static final Pattern ATTRIBUTE = Pattern.compile(
            "(?:^|\\s)([\\w:.-]+)\\s*=\\s*(?:\"[^\"]*\"|'[^']*')");
    private Map<Integer, List<Usage>> index;

    // 每个会话只构建一次. 失败或中断的扫描不发布.
    synchronized List<Usage> lookup(Workspace workspace, ResourceTable table, int id) throws IOException {
        check(workspace);
        if (index == null) {
            var collected = new LinkedHashSet<Usage>();
            Set<String> xml = new LinkedHashSet<>();
            xml.add("AndroidManifest.xml");
            for (var entry : table.entries()) {
                for (var variant : entry.variants()) {
                    if (!variant.path().isEmpty() && !entry.type().equals("raw")
                            && (variant.path().endsWith(".xml") || AndroidXmlService.isResource(workspace,
                            workspace.findNodeByPath(variant.path())))) {
                        xml.add(variant.path());
                    }
                    add(table, collected, entry.hex(), variant.reference(),
                            variant.themeAttribute() ? "theme-attribute" : "alias");
                    add(table, collected, entry.hex(), variant.parent(), "style");
                    for (var item : variant.items()) {
                        add(table, collected, entry.hex(), item.keyId(), "attribute");
                        add(table, collected, entry.hex(), item.reference(), "item");
                    }
                }
            }
            // 与宿主采用的主定义对齐, 不把另一份同名类的指令序号套在主定义上.
            Map<String, String> definitions = new HashMap<>();
            for (var type : workspace.androidClasses()) {
                definitions.put(type.fullPath(), type.dexEntryName());
            }
            for (var dex : workspace.dexInfos()) {
                check(workspace);
                var node = workspace.findNodeByPath(dex.entryName());
                if (node == null || !node.getFullPath().equals(dex.entryName())) {
                    throw new IOException("DEX 不可用: " + dex.entryName());
                }
                var hits = DexResourceScanner.scan(table, node.readBytes(), LIMIT - collected.size());
                if (collected.size() + hits.size() >= LIMIT) {
                    throw new IOException("DEX 资源引用超限");
                }
                for (Usage hit : hits) {
                    if (dex.entryName().equals(definitions.get(hit.path()))) {
                        collected.add(hit);
                    }
                }
            }
            scanXml(workspace, table, xml, collected);
            check(workspace);
            Map<Integer, List<Usage>> grouped = new HashMap<>();
            for (Usage usage : collected) {
                grouped.computeIfAbsent(usage.id(), _ -> new ArrayList<>()).add(usage);
            }
            grouped.replaceAll((_, rows) -> List.copyOf(rows));
            index = grouped;
        }
        return index.getOrDefault(id, List.of());
    }

    // 表内引用保存发起方编号, 可反向打开该资源.
    private static void add(Table table, Set<Usage> result, String source, int target, String kind) throws IOException {
        if (target != 0 && table.find(target).isPresent()) {
            result.add(new Usage(target, "resources.arsc", source, -1, 0, kind, false));
            checkSize(result);
        }
    }

    // 只扫描表里实际引用的 XML 及清单, 不猜测 assets 中的字符串.
    private static void scanXml(Workspace workspace, ResourceTable table, Set<String> paths, Set<Usage> result)
            throws IOException {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        long budget = ApkLimits.MAX_DEX_BYTES;
        for (String path : paths) {
            check(workspace);
            var node = workspace.findNodeByPath(path);
            if (node == null || !node.getFullPath().equals(path) || node.isClassFile()
                    || node.getSize() > ApkLimits.MAX_MANIFEST_BYTES) {
                continue;
            }
            byte[] bytes = node.readBytes();
            if (bytes == null || bytes.length < 4) {
                continue;
            }
            budget -= bytes.length;
            if (budget < 0) {
                throw new IOException("XML 资源引用扫描超限");
            }
            try {
                var doc = bytes[0] == 3 ? table.document(bytes) : new ResourceTable.Document(null, table.xml(bytes));
                attributes(table, factory, path, doc.text(), doc.binary(), result);
            } catch (XMLStreamException | RuntimeException | IOException | StackOverflowError failure) {
                LOG.warn("跳过无法解码的资源 XML: {}", path, failure);
            }
            checkSize(result);
        }
    }

    // 二进制属性直接读类型及编号. 用相同序列化结果定位显示行, 不使用编译前行号.
    private static void attributes(Table table, XMLInputFactory factory, String path, String text,
                                   ResXmlDocument binary, Set<Usage> result) throws XMLStreamException {
        String[] lines = text.split("\\r\\n?|\\n", -1);
        var reader = factory.createXMLStreamReader(new StringReader(text));
        int lastEnd = 0;
        var elements = binary == null ? null : binary.recursiveElements();
        try {
            while (reader.hasNext() && result.size() < LIMIT) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT) {
                    continue;
                }
                int end = reader.getLocation().getLineNumber();
                // 压缩 XML 的同一行可能包含大量元素, 不为每个标签重扫整行.
                boolean sameLine = end > 0 && end == lastEnd;
                Map<String, Integer> positions = sameLine ? Map.of() : attributeLines(lines, end, lastEnd);
                lastEnd = end;
                if (elements != null) {
                    if (!elements.hasNext()) {
                        break;
                    }
                    var attrs = elements.next().getAttributes();
                    while (attrs.hasNext()) {
                        var attr = attrs.next();
                        int line = sameLine ? end : positions.getOrDefault(attr.decodeName(true),
                                positions.getOrDefault(attr.getName(true), 0));
                        if (attr.getValueType() == ValueType.REFERENCE || attr.getValueType() == ValueType.ATTRIBUTE) {
                            xmlHit(table, result, path, line, attr.getData());
                        }
                        xmlHit(table, result, path, line, attr.getNameId());
                    }
                } else {
                    for (int i = 0; i < reader.getAttributeCount(); i++) {
                        String prefix = reader.getAttributePrefix(i);
                        String name = (prefix.isEmpty() ? "" : prefix + ":") + reader.getAttributeLocalName(i);
                        int line = sameLine ? end : positions.getOrDefault(name, 0);
                        String value = reader.getAttributeValue(i);
                        if (value.startsWith("@") || value.startsWith("?")) {
                            table.resolve(value).ifPresent(entry -> xmlHit(table, result, path, line, entry.id()));
                        }
                    }
                }
            }
        } finally {
            reader.close();
        }
    }

    // 仅处理当前开始标签. 无法唯一确认行号时返回 0 只打开文件.
    private static Map<String, Integer> attributeLines(String[] lines, int end, int lastEnd) {
        Map<String, Integer> positions = new HashMap<>();
        for (int line = Math.min(end, lines.length); line >= Math.max(1, lastEnd); line--) {
            String text = lines[line - 1];
            var matcher = ATTRIBUTE.matcher(text);
            while (matcher.find()) {
                positions.put(matcher.group(1), line);
            }
            if (text.indexOf('<') >= 0) {
                break;
            }
        }
        return positions;
    }

    // 同一行内相同编号只计一次.
    private static void xmlHit(Table table, Set<Usage> result, String path, int line, int id) {
        if (id != 0 && table.find(id).isPresent()) {
            result.add(new Usage(id, path, "", -1, line, "xml", false));
        }
    }

    // 只发布完整的有界结果.
    private static void checkSize(Set<Usage> result) throws IOException {
        if (result.size() >= LIMIT) {
            throw new IOException("资源引用超限");
        }
    }

    // 工作区关闭时立即终止后续扫描.
    private static void check(Workspace workspace) throws InterruptedIOException {
        if (workspace.isClosed() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("资源查询已取消");
        }
    }
}

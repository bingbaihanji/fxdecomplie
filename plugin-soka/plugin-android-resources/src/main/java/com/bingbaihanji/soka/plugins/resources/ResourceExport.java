package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.ApkLimits;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipOutputStream;

/** 从工作区导出选定的资源和引用快照, 不触发额外的全表扫描. */
final class ResourceExport {
    // 使用宿主提供的 Jackson 流式输出复合值和引用位置.
    private static final ObjectMapper JSON = new ObjectMapper();
    // 限制分组和索引持有的变体数量, 不依赖压缩后的文件大小.
    private static final int MAX_VARIANTS = 1_000_000;

    // 禁止实例化.
    private ResourceExport() {
        throw new AssertionError();
    }

    /** 后台写入单个 ZIP, 引用列表可为空, 仅成功关闭归档后发布结果. */
    static void write(Workspace workspace, Table table, List<Entry> entries, List<Usage> usages, Path destination)
            throws IOException {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(entries, "entries");
        Path target = Objects.requireNonNull(destination, "destination").toAbsolutePath().normalize();
        ResourceExportZip.check(workspace);
        Path source = workspace.getSourceFile().toPath();
        if (target.getParent() == null || target.equals(source.toAbsolutePath().normalize())
                || Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || Files.exists(source) && Files.isSameFile(source, target))) {
            throw new IOException("资源导出目标不是普通文件或与工作区源文件相同");
        }

        // 临时文件与目标同卷, 写入中断或关闭失败时保留已有导出文件.
        Path temp = Files.createTempFile(target.getParent(), ".soka-resources-", ".tmp");
        try {
            try (var file = Files.newOutputStream(temp);
                 var zip = new ZipOutputStream(new BufferedOutputStream(file))) {
                archive(workspace, table, entries, usages == null ? List.of() : usages,
                        new ResourceExportZip(workspace, zip));
            }
            ResourceExportZip.check(workspace);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                // 不支持原子移动时只创建新目标, 不先删除用户的旧文件.
                Files.move(temp, target);
            }
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // 只处理调用方选中的条目, 同一路径即使被多种配置引用也只读取一次.
    private static void archive(Workspace workspace, Table table, List<Entry> entries, List<Usage> usages,
                                ResourceExportZip out) throws IOException {
        Map<Integer, Entry> selected = new LinkedHashMap<>();
        Map<String, ExportedFile> files = new HashMap<>();
        ResourceExportStrings strings = new ResourceExportStrings();
        int remaining = MAX_VARIANTS;
        for (Entry entry : entries) {
            ResourceExportZip.check(workspace);
            Entry previous = selected.putIfAbsent(entry.id(), entry);
            if (previous != null) {
                if (!previous.equals(entry)) {
                    throw new IOException("资源编号冲突: " + entry.hex());
                }
                continue;
            }
            remaining -= Math.max(1, entry.variants().size());
            if (remaining < 0) {
                throw new IOException("资源导出配置数超过限额");
            }
            for (Variant variant : entry.variants()) {
                ResourceExportZip.check(workspace);
                String path = variant.path();
                if (path != null && !path.isEmpty() && !files.containsKey(path)) {
                    files.put(path, exportFile(workspace, table, out, path));
                }
                if ("string".equals(entry.type())) {
                    strings.add(entry, variant);
                }
            }
        }
        strings.write(out);
        writeIds(out, selected.values(), files);
        writeUsages(workspace, out, selected.keySet(), usages);
    }

    // 禁止类名回退匹配, 只读取路径完全一致的原始资源节点.
    private static ExportedFile exportFile(Workspace workspace, Table table, ResourceExportZip out, String path)
            throws IOException {
        ResourceExportZip.validate(path);
        FileTreeNode node = workspace.findNodeByPath(path);
        if (node == null || !path.equals(node.getFullPath()) || node.isClassFile()
                || "AndroidManifest.xml".equals(path) || node.getSize() > ApkLimits.MAX_RESOURCE_BYTES) {
            throw new IOException("找不到原始资源或资源过大: " + path);
        }
        byte[] bytes = node.readBytes();
        ResourceExportZip.check(workspace);
        if (bytes == null || bytes.length > ApkLimits.MAX_RESOURCE_BYTES) {
            throw new IOException("无法读取资源或资源过大: " + path);
        }
        String raw = out.begin("raw/" + path);
        out.write(bytes);

        // 资源混淆可能移除扩展名, 同时识别二进制 XML 的块头.
        boolean binaryXml = bytes.length >= 4 && bytes[0] == 3 && bytes[1] == 0 && bytes[2] == 8 && bytes[3] == 0;
        boolean xml = path.toLowerCase(Locale.ROOT).endsWith(".xml");
        if (!xml && !binaryXml) {
            return new ExportedFile(raw, "");
        }
        if (bytes.length > ApkLimits.MAX_MANIFEST_BYTES) {
            throw new IOException("XML 资源超过解码限额: " + path);
        }
        String text = table.xml(bytes);
        if (text == null || text.isBlank()) {
            throw new IOException("资源 XML 解码结果为空: " + path);
        }
        String decoded = out.begin("decoded/" + path + (xml ? "" : ".xml"));
        try (Writer writer = out.writer()) {
            writer.write(text);
        }
        return new ExportedFile(raw, decoded);
    }

    // 十六进制编号直接映射到完整名称和各配置, 保留值资源及复杂样式的内容.
    private static void writeIds(ResourceExportZip out, Iterable<Entry> entries, Map<String, ExportedFile> files)
            throws IOException {
        out.begin("ids.json");
        try (JsonGenerator json = JSON.createGenerator(out)) {
            json.writeStartObject();
            for (Entry entry : entries) {
                json.writeObjectFieldStart(entry.hex());
                json.writeStringField("packageName", entry.packageName());
                json.writeStringField("type", entry.type());
                json.writeStringField("name", entry.name());
                json.writeStringField("key", entry.key());
                json.writeArrayFieldStart("variants");
                for (Variant variant : entry.variants()) {
                    json.writeStartObject();
                    json.writeStringField("config", variant.config());
                    json.writeStringField("locale", variant.locale());
                    json.writeStringField("value", variant.value());
                    json.writeNumberField("reference", variant.reference());
                    json.writeBooleanField("themeAttribute", variant.themeAttribute());
                    json.writeNumberField("parent", variant.parent());
                    json.writeObjectField("items", variant.items());
                    ExportedFile file = files.get(variant.path());
                    if (file != null) {
                        json.writeStringField("path", variant.path());
                        json.writeStringField("raw", file.raw());
                        json.writeStringField("decoded", file.decoded());
                    }
                    json.writeEndObject();
                }
                json.writeEndArray();
                json.writeEndObject();
            }
            json.writeEndObject();
        }
    }

    // 只保留本次所选编号的用法, 不把候选引用升级为已确认引用.
    private static void writeUsages(Workspace workspace, ResourceExportZip out, Set<Integer> ids, List<Usage> usages)
            throws IOException {
        out.begin("usages.json");
        try (JsonGenerator json = JSON.createGenerator(out)) {
            json.writeStartArray();
            for (Usage usage : usages) {
                ResourceExportZip.check(workspace);
                if (ids.contains(usage.id())) {
                    json.writeObject(usage);
                }
            }
            json.writeEndArray();
        }
    }

    /** 原件与解码副本在 ZIP 中的实际路径. */
    private record ExportedFile(String raw, String decoded) { }
}

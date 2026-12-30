package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidResourceProvider;
import com.bingbaihanji.soka.service.android.ApkLimits;
import com.reandroid.arsc.chunk.TableBlock;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import com.reandroid.xml.XMLFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 当前 APK 独占的表和名称索引. 反向索引只在首次查找用法时构建. */
final class ResourceTable implements AndroidResourceProvider.Session {
    // Java 和 Smali 都要求完整的资源字段表达式.
    private static final Pattern JAVA = Pattern.compile("(?:(.+)\\.)?R\\.(\\w+)\\.([\\w$]+)");
    private static final Pattern SMALI = Pattern.compile("L(.+)/R\\$(\\w+);->([\\w$]+):I");
    private final TableBlock block;
    private final List<Entry> entries;
    private final Map<Integer, Entry> ids = new HashMap<>();
    private final Map<String, Integer> names = new HashMap<>();
    // 编译后的 Java 字段可能重名, 不能使原始 XML 名称也产生歧义.
    private final Map<String, Integer> fields = new HashMap<>();
    // 文件路径可能经过压缩, 不能依赖目录和扩展名还原资源类型.
    private final Map<String, Set<String>> fileTypes = new HashMap<>();
    private final ResourceReferences references = new ResourceReferences();

    // 保留冲突标记, 同名不同包时只能按包名查询.
    ResourceTable(TableBlock block, List<Entry> entries) throws IOException {
        this.block = block;
        this.entries = List.copyOf(entries);
        for (Entry entry : entries) {
            if (ids.put(entry.id(), entry) != null) {
                throw new IOException("重复资源编号: " + entry.hex());
            }
            for (var variant : entry.variants()) {
                if (!variant.path().isEmpty()) {
                    fileTypes.computeIfAbsent(variant.path(), _ -> new HashSet<>()).add(entry.type());
                }
            }
            index(names, entry, entry.key());
            index(fields, entry, entry.key().replace('.', '_'));
        }
    }

    // 名称冲突不默认选择任意一个条目.
    private static void index(Map<String, Integer> names, Entry entry, String key) {
        names.merge(key, entry.id(), (a, b) -> a.equals(b) ? a : 0);
        names.merge(entry.packageName() + ":" + key, entry.id(), (a, b) -> a.equals(b) ? a : 0);
    }

    /** 获取不可变列表. */
    @Override
    public List<Entry> entries() {
        return entries;
    }

    /** 按原始编号查询. */
    @Override
    public Optional<Entry> find(int id) {
        return Optional.ofNullable(ids.get(id));
    }

    /** 统一解析整数, XML, Java 和 Smali 表达式. */
    @Override
    public Optional<Entry> resolve(String token) {
        if (token == null || token.isBlank() || token.length() > 1024) {
            return Optional.empty();
        }
        String key = token.strip();
        if (key.startsWith("@+") || key.startsWith("@*")) {
            key = key.substring(2);
        } else if (key.startsWith("@") || key.startsWith("?")) {
            key = key.substring(1);
        }
        if (!key.isEmpty() && (Character.isDigit(key.charAt(0)) || key.startsWith("-"))) {
            try {
                if (key.startsWith("0x") || key.startsWith("0X")) {
                    return find(Integer.parseUnsignedInt(key, 2, key.length(), 16));
                }
                return find(key.startsWith("-") ? Integer.parseInt(key) : Integer.parseUnsignedInt(key));
            } catch (NumberFormatException invalid) {
                return Optional.empty();
            }
        }
        var field = (key.startsWith("L") && key.contains(";->") ? SMALI : JAVA).matcher(key);
        if (field.matches()) {
            String pkg = field.group(1);
            key = (pkg == null ? "" : pkg.replace('/', '.') + ":") + field.group(2) + "/" + field.group(3);
            return find(fields.getOrDefault(key, 0));
        }
        return find(names.getOrDefault(key, 0));
    }

    /** 仅查询资源表中确实存在的文件. */
    @Override
    public boolean hasFileType(String path, String type) {
        return fileTypes.getOrDefault(path, Set.of()).contains(type);
    }

    /** 序列化时解析库可能填充缓存, 仅对当前表的 XML 解码串行化. */
    @Override
    public synchronized String xml(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 4 || bytes.length > ApkLimits.MAX_MANIFEST_BYTES) {
            throw new IOException("XML 长度无效");
        }
        if (bytes[0] != 3) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (text.stripLeading().startsWith("<")) {
                return text;
            }
            throw new IOException("不是安卓 XML");
        }
        return document(bytes).text();
    }

    /** 显示行号与原始类型化属性来自同一序列化结果. */
    record Document(ResXmlDocument binary, String text) { }

    // 限制字符串池重复引用造成的输出膨胀, 不等构造完整超大字符串后再检查.
    synchronized Document document(byte[] bytes) throws IOException {
        try {
            ChunkBounds.check(bytes, 3);
            var document = new ResXmlDocument();
            document.setPackageBlock(block.pickOrEmptyPackage());
            document.readBytes(new ByteArrayInputStream(bytes));
            if (document.getDocumentElement() == null) {
                throw new IOException("XML 解码结果无效");
            }
            StringBuilder text = new StringBuilder();
            Writer writer = new Writer() {
                /** 只保留限额内的字符. */
                @Override
                public void write(char[] data, int offset, int length) throws IOException {
                    if (length > ApkLimits.MAX_MANIFEST_BYTES - text.length()) {
                        throw new IOException("XML 解码结果超过限额");
                    }
                    text.append(data, offset, length);
                }

                /** 内存缓冲无需刷盘. */
                @Override
                public void flush() { }

                /** 无外部句柄. */
                @Override
                public void close() { }
            };
            var serializer = XMLFactory.newSerializer(writer);
            document.serialize(serializer);
            serializer.flush();
            return new Document(document, text.toString().replace("\r\n", "\n"));
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("二进制 XML 解码失败", e);
        }
    }

    /** 复用同一份反向索引. */
    @Override
    public List<Usage> usages(Workspace workspace, int id) throws IOException {
        return references.lookup(workspace, this, id);
    }

    /** 导出当前工作区选中的条目. */
    @Override
    public void export(Workspace workspace, List<Entry> selected, List<Usage> usages, Path destination)
            throws IOException {
        ResourceExport.write(workspace, this, selected, usages, destination);
    }
}

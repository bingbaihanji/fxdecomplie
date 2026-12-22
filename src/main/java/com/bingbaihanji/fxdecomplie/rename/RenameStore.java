package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.AppPaths;
import com.bingbaihanji.fxdecomplie.util.io.AtomicFile;
import com.bingbaihanji.fxdecomplie.util.io.ByteUtils;
import com.bingbaihanji.utils.json.JSONUtils;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 重命名条目的文件持久化 I/O:存储路径解析、JSON 读写、快照备份与恢复
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameStore {

    /** 沿用 RenameService 的日志分类,保持原有日志输出不变 */
    private static final Logger log = LoggerFactory.getLogger(RenameService.class);

    /** Jackson ObjectMapper:注册了 RenameEntry 自定义序列化器 */
    private static final ObjectMapper MAPPER = JSONUtils.getPrettyMapper().copy()
            .registerModule(new SimpleModule()
                    .addSerializer(RenameEntry.class, new RenameEntrySerializer())
                    .addDeserializer(RenameEntry.class, new RenameEntryDeserializer()));

    private static final TypeReference<List<RenameEntry>> LIST_TYPE = new TypeReference<>() {
    };

    /** 重命名文件存储根目录(可被外部设置覆盖) */
    private static volatile Path rootDir;

    private RenameStore() {
        throw new AssertionError("utility class");
    }

    private static Path getRootDir() {
        return rootDir != null ? rootDir : AppPaths.renamesDir();
    }

    static void setRootDir(Path dir) {
        rootDir = dir;
    }

    /**
     * 读取工作区重命名文件的原始条目列表
     *
     * @return 文件不存在、读取失败或 JSON 内容为 null 时返回 null;否则返回解析出的列表(元素可能为 null)
     */
    static List<RenameEntry> read(String workspaceHash) {
        Path file = resolveFile(workspaceHash);
        if (!Files.isRegularFile(file)) {
            Path legacyFile = resolveLegacyFile(workspaceHash);
            if (!Files.isRegularFile(legacyFile)) {
                return null;
            }
            file = legacyFile;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            return MAPPER.readValue(json, LIST_TYPE);
        } catch (IOException | RuntimeException e) {
            log.debug("读取重命名文件失败: {}", file, e);
            return null;
        }
    }

    /**
     * 原子写入重命名文件
     *
     * <p>通过 {@link AtomicFile} 保证写入完整性:先写 .new 文件,成功后原子重命名
     * 写入前自动创建快照备份</p>
     */
    static boolean write(String workspaceHash, List<RenameEntry> list) {
        Path file = resolveFile(workspaceHash);
        try {
            Files.createDirectories(file.getParent());
            snapshotRenameFile(file); // 写入前备份旧文件
            AtomicFile af = new AtomicFile(file.toFile());
            af.write(os -> {
                try {
                    os.write(MAPPER.writeValueAsString(list).getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            return true;
        } catch (IOException | RuntimeException e) {
            log.error("保存重命名失败", e);
            return false;
        }
    }

    /** 用最近一次快照恢复重命名文件;无快照或失败返回 false */
    static boolean restoreLatestBackup(String workspaceHash) {
        Path file = resolveFile(workspaceHash);
        Path parent = file.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return false;
        }
        String prefix = file.getFileName() + ".bak.";
        try (Stream<Path> stream = Files.list(parent)) {
            Optional<Path> latest = stream
                    .filter(path -> path.getFileName().toString().startsWith(prefix))
                    .max(Comparator.comparing(path -> path.getFileName().toString()));
            if (latest.isEmpty()) {
                return false;
            }
            Files.copy(latest.get(), file, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.error("恢复重命名快照失败", e);
            return false;
        }
    }

    /** 创建重命名文件的快照备份(带时间戳),用于支持恢复操作 */
    private static void snapshotRenameFile(Path file) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        Path backup = file.resolveSibling(file.getFileName() + ".bak." + System.currentTimeMillis());
        try {
            Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.debug("创建重命名快照失败: {}", backup, e);
        }
    }

    /** 计算重命名文件的存储路径(使用 SHA-256 哈希避免文件名冲突) */
    private static Path resolveFile(String workspaceHash) {
        return getRootDir().resolve(workspaceHashDigest(workspaceHash) + ".json");
    }

    /** 兼容旧版文件命名方式:直接使用工作区哈希(替换非法字符)作为文件名 */
    private static Path resolveLegacyFile(String workspaceHash) {
        String safe = (workspaceHash == null ? "" : workspaceHash).replaceAll("[\\\\/:*?\"<>|]", "_");
        return getRootDir().resolve(safe + ".json");
    }

    /** 对工作区哈希进行 SHA-256 摘要,取前 16 字节 (32 位十六进制)作为文件名 */
    private static String workspaceHashDigest(String workspaceHash) {
        return ByteUtils.sha256Hex(workspaceHash == null ? "" : workspaceHash).substring(0, 32);
    }

    /**
     * Jackson 自定义序列化器:确保 RenameEntry 字段使用友好名称
     */
    private static final class RenameEntrySerializer extends JsonSerializer<RenameEntry> {

        @Override
        public void serialize(RenameEntry value, JsonGenerator gen,
                              SerializerProvider serializers) throws IOException {
            gen.writeStartObject();
            gen.writeStringField("type", value.type());
            gen.writeStringField("className", value.className());
            gen.writeStringField("oldName", value.oldName());
            gen.writeStringField("newName", value.newName());
            gen.writeStringField("desc", value.desc());
            gen.writeEndObject();
        }
    }

    /**
     * Jackson 自定义反序列化器:处理 null 值安全回退,忽略未知字段保证向前兼容
     */
    private static final class RenameEntryDeserializer extends JsonDeserializer<RenameEntry> {

        @Override
        public RenameEntry deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String type = "";
            String className = "";
            String oldName = "";
            String newName = "";
            String desc = "";
            if (p.currentToken() != JsonToken.START_OBJECT) {
                p.nextToken();
            }
            while (p.nextToken() != JsonToken.END_OBJECT) {
                String fieldName = p.currentName();
                p.nextToken();
                switch (fieldName) {
                    case "type" -> type = p.getValueAsString("");
                    case "className" -> className = p.getValueAsString("");
                    case "oldName" -> oldName = p.getValueAsString("");
                    case "newName" -> newName = p.getValueAsString("");
                    case "desc" -> desc = p.getValueAsString("");
                    default -> p.skipChildren(); // 忽略未知字段,保证向前兼容
                }
            }
            return new RenameEntry(type, className, oldName, newName, desc);
        }
    }
}

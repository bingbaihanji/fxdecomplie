package com.bingbaihanji.soka.service.cache;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.decompiler.BdecDexClasses;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.util.io.ByteUtils;

import java.io.File;
import java.util.Map;

/**
 * 反编译缓存键工厂 — 全项目唯一的键计算入口.
 *
 * @author bingbaihanji
 * @date 2026-10-29
 */
public final class CacheKeys {

    /** 反编译输出语义变化时递增,使旧缓存自然失效 */
    public static final int KEY_VERSION = 2;

    /** JADX 去混淆重命名状态版本(与 JADX 插件同步) */
    public static final String JADX_RENAME_STATE_VERSION = "project-rename-sync-v1";

    private CacheKeys() {
        throw new AssertionError("utility class");
    }

    /** 工作区身份 = 绝对路径 + 内容戳(mtime_size) */
    public static String workspaceId(Workspace workspace) {
        File source = workspace.getSourceFile();
        return source.getAbsolutePath() + "|" + workspace.getContentStamp();
    }

    /**
     * 类内容指纹 = SHA-256 前 16 位十六进制.
     *
     * <p>null 或空字节返回哨兵值 "0"(不是合法的 16 位十六进制指纹),用于表示类字节缺失;
     * {@link ByteUtils#sha256Hex(byte[])} 本身则拒绝 null.</p>
     */
    public static String classFingerprint(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "0";
        }
        return ByteUtils.sha256Hex(bytes).substring(0, 16);
    }

    /** 选项哈希;JADX 开启反混淆时追加重命名状态版本 */
    public static String optionsHash(DecompilerTypeEnum engine, Map<String, String> options) {
        Map<String, String> safeOptions = options == null ? Map.of() : options;
        String hash = DecompilerOptions.hash(safeOptions);
        if ("jadx".equalsIgnoreCase(engine.name())
                && Boolean.parseBoolean(safeOptions.getOrDefault("deobfuscationOn", "false"))) {
            return hash + "_" + JADX_RENAME_STATE_VERSION;
        }
        return hash;
    }

    /** 构造类级缓存键 */
    public static CodeCacheKey forClass(Workspace workspace, byte[] classBytes,
                                        String internalName, DecompilerTypeEnum engine,
                                        Map<String, String> options) {
        return new CodeCacheKey(workspaceId(workspace), classFingerprint(classBytes),
                internalName, engine, versionedOptions(engine, options), KEY_VERSION);
    }

    /** 原生 DEX 缓存按来源 DEX 和目标类隔离, 不与转换后 class 的键互通. */
    public static CodeCacheKey forDex(Workspace workspace, String sha256, String internalName,
                                      DecompilerTypeEnum engine, Map<String, String> options) {
        String fingerprint = ByteUtils.sha256Hex("dex:" + sha256 + dependencies(workspace, engine)).substring(0, 16);
        return new CodeCacheKey(workspaceId(workspace), fingerprint, internalName, engine,
                versionedOptions(engine, options), KEY_VERSION);
    }

    // 只对原生 bdec 追加工作区闭包, 其他插件保持已有缓存键.
    static String dependencies(Workspace workspace, DecompilerTypeEnum engine) {
        return DecompilerTypeEnum.BDEC.equals(engine) && workspace.kind().isAndroid()
                ? BdecDexClasses.dexDependencies(workspace) : "";
    }

    // 插件升级后隔离所有源码缓存, 不改变原有的引擎名称和配置身份.
    static String versionedOptions(DecompilerTypeEnum engine, Map<String, String> options) {
        return DecompilerOptions.hash(Map.of("version", engine.version(), "options", optionsHash(engine, options)));
    }
}

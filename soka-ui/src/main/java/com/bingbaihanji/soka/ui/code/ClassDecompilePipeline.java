package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.OpenFile;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.cache.SourceSnapshotCache;
import com.bingbaihanji.soka.service.decompile.ClassSourceRequest;
import com.bingbaihanji.soka.service.decompile.ClassSourceService;
import com.bingbaihanji.soka.ui.outline.OutlineParser;

import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 反编译及展示元数据组装的共享流程(打开与刷新 class 标签共用)
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
final class ClassDecompilePipeline {

    /** 超过该大小时跳过源码 metadata 提取,避免打开大类时延迟首屏显示 */
    private static final int METADATA_SOURCE_THRESHOLD = 500_000;

    /** 交互打开 class 的反编译超时,避免坏类/混淆类长时间占住首屏 */
    private static final int INTERACTIVE_TIMEOUT_SECONDS = 15;

    /** 共享的类源码加载服务(含 L2/L3 缓存) */
    private final ClassSourceService sourceService;

    /** 全文搜索快照缓存(重命名变化时按工作区失效) */
    private final SourceSnapshotCache sourceSnapshots;

    /** 重命名状态变化通知回调(切换回 FX 线程执行) */
    private final Consumer<Workspace> renameStateNotifier;

    ClassDecompilePipeline(ClassSourceService sourceService, SourceSnapshotCache sourceSnapshots,
                           Consumer<Workspace> renameStateNotifier) {
        this.sourceService = sourceService;
        this.sourceSnapshots = sourceSnapshots;
        this.renameStateNotifier = renameStateNotifier;
    }

    /** 由 class 文件完整路径提取内部名(去 .class 后缀) */
    static String internalNameOf(String fullPath) {
        return fullPath.endsWith(".class") ? fullPath.substring(0, fullPath.length() - 6) : fullPath;
    }

    /** 反编译前记录工作区 hash 与重命名数量,用于判断反编译期间是否发生重命名 */
    RenameBaseline captureRenameBaseline(Workspace workspace) {
        String workspaceHash = CommentScope.of(workspace, "").workspaceHash();
        int renameCount = RenameService.loadAll(workspaceHash).size();
        return new RenameBaseline(workspaceHash, renameCount);
    }

    /** 共享的反编译+缓存逻辑:委托给 ClassSourceService,与 MCP 使用同一套缓存与重命名语义 */
    DecompileResult decompile(String fullPath, DecompilerTypeEnum engine, byte[] bytes,
                              Workspace workspace, boolean bypassCache, BooleanSupplier active) {
        ClassSourceRequest request = new ClassSourceRequest(
                workspace, fullPath, bytes, engine, Map.of(), false, true,
                INTERACTIVE_TIMEOUT_SECONDS, active);
        var result = bypassCache ? sourceService.reload(request) : sourceService.load(request);
        return new DecompileResult(result.sourceCode(), result.engine(), result.nativeDex(), result.failure());
    }

    /**
     * 从反编译结果重建展示元数据,应用展示类名并组装 OpenFile;
     * 反编译期间发生重命名时失效搜索快照并通知刷新.
     */
    AssembledSource assemble(DecompileResult result, byte[] bytes, String fullPath,
                             String internalName, Workspace workspace, RenameBaseline baseline) {
        String sourceCode = result.sourceCode();
        // 元数据从最终展示源码重建,保证 Ctrl+Click 坐标和可见名称一致
        CodeMetadata metadata = sourceCode != null && sourceCode.length() <= METADATA_SOURCE_THRESHOLD
                ? OutlineParser.extractMetadata(sourceCode, bytes)
                : new CodeMetadata(Map.of());
        DecompilerTypeEnum usedEngine = result.engine();
        String displayName = RenameService
                .displayClassName(internalName, baseline.workspaceHash());
        int renameCountAfterDisplay = RenameService
                .loadAll(baseline.workspaceHash()).size();
        if (renameCountAfterDisplay != baseline.renameCount() && workspace != null) {
            sourceSnapshots.invalidateWorkspace(workspace);
            renameStateNotifier.accept(workspace);
        }
        OpenFile openFile = new OpenFile(displayName, fullPath, sourceCode, usedEngine);
        return new AssembledSource(metadata, usedEngine, openFile);
    }

    /** 反编译前重命名基线 */
    record RenameBaseline(String workspaceHash, int renameCount) {
    }

    /** 反编译结果,包含源码和实际使用的引擎 */
    record DecompileResult(String sourceCode, DecompilerTypeEnum engine, boolean nativeDex, boolean failure) {
        // 输入格式不是引擎标识, 只附在状态栏, 不写入引擎配置或导出源码.
        String engineLabel(Workspace workspace) {
            return workspace.kind().isAndroid() && !failure
                    ? engine.name() + (nativeDex ? " · DEX" : " · JVM") : engine.name();
        }
    }

    /** 组装完成的展示数据 */
    record AssembledSource(CodeMetadata metadata, DecompilerTypeEnum usedEngine, OpenFile openFile) {
    }
}

package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.bdec.dex.DexClassPath;
import com.bingbaihanji.bdec.dex.DexFrontend;
import com.bingbaihanji.bdec.dex.DexFrontend.ClassPreview;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.model.android.DexInfo;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.DexDisassembly;
import com.bingbaihanji.soka.util.io.ByteUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;

/** 每代 Android 工作区的原生整类验证. 不持有工作区, 文件句柄或转换后的 class. */
public final class BdecDexClasses {
    private static final Logger log = LoggerFactory.getLogger(BdecDexClasses.class);
    // 整类接口要求一次提供所有 DEX, 不能截断依赖后继续推断.
    private static final long MAX_INPUT = 64L << 20;
    // 工作区关闭主动清理, 弱键用于代次被替换的情况. 值不持有工作区或代次令牌.
    private static final Map<Object, BdecDexClasses> SESSIONS = new WeakHashMap<>();
    // 同一份元数据按内部名, 包和 DEX 条目提供不同视图.
    private final Map<String, DexClassInfo> classes = new HashMap<>();
    private final Map<String, List<DexClassInfo>> packages = new HashMap<>();
    private final Map<String, String> representatives = new HashMap<>();
    // 允许 JVM 在内存紧张时释放原始字节和最近验证的行表.
    private SoftReference<Map<String, byte[]>> inputs = new SoftReference<>(null);
    private volatile SoftReference<Verified> recent = new SoftReference<>(null);

    /** 只复用最近一次完整验证的行表, 供 CFG 反查. */
    private record Verified(String owner, List<BdecDexLibraries.Archive> libraries, ClassPreview preview) { }

    // 同一 APK 的多个类共享只读的声明索引, 不触发 JVM 工作区索引构建.
    private BdecDexClasses(Workspace workspace) {
        for (var info : workspace.androidClasses()) {
            String name = info.internalName();
            classes.put(name, info);
            representatives.putIfAbsent(info.dexEntryName(), name);
            String pkg = name.substring(0, Math.max(0, name.lastIndexOf('/'))).replace('/', '.');
            packages.computeIfAbsent(pkg, _ -> new ArrayList<>()).add(info);
        }
    }

    /** 整类候选依赖所有 DEX 和本机声明, 不能仅按目标 DEX 的哈希复用源码. */
    public static String dexDependencies(Workspace workspace) {
        try {
            var paths = BdecDexLibraries.paths(workspace.androidInfo());
            return ByteUtils.sha256Hex("verified-v1:" + workspace.completeDexIndex() + ":" + workspace.dexInfos()
                    + ":" + BdecDexLibraries.stamps(paths));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException unavailable) {
            log.debug("原生 DEX 外部依赖不可用", unavailable);
            return "unavailable";
        }
    }

    // 严格比较不读写浏览快照. 总预算或输入完整性不足时先拒绝, 不构建大量声明.
    static Optional<ClassPreview> assess(Workspace workspace, Object revision, boolean cache, String owner,
                                         DexDecompiler.Input input) {
        if (!workspace.completeDexIndex() || owner.contains("$") || workspace.dexInfos().stream()
                .mapToLong(DexInfo::size).sum() > MAX_INPUT) {
            return Optional.empty();
        }
        var session = cache ? session(revision, workspace) : new BdecDexClasses(workspace);
        return session.verified(workspace, owner, input);
    }

    // 声明索引在锁外构建, 关闭后不重新登记失效代次.
    private static BdecDexClasses session(Object revision, Workspace workspace) {
        synchronized (SESSIONS) {
            var existing = SESSIONS.get(revision);
            if (existing != null) {
                return existing;
            }
        }
        var created = new BdecDexClasses(workspace);
        synchronized (SESSIONS) {
            checkActive(workspace);
            if (workspace.dependencyRevision() != revision) {
                throw new CancellationException();
            }
            return SESSIONS.computeIfAbsent(revision, _ -> created);
        }
    }

    // 刷新和关闭时同时丢弃原始字节与整类行表.
    static void invalidate(Object revision) {
        synchronized (SESSIONS) {
            SESSIONS.remove(revision);
        }
    }

    // 未能证明完整性时只返回空结果, 不向外发布部分方法或原生行表.
    private Optional<ClassPreview> verified(Workspace workspace, String owner, DexDecompiler.Input input) {
        var target = classes.get(owner);
        if (target == null || !target.dexEntryName().equals(input.entryName())
                || workspace.dexInput(owner).orElse(null) != input) {
            return Optional.empty();
        }
        try {
            checkActive(workspace);
            var paths = BdecDexLibraries.paths(workspace.androidInfo());
            var stamps = BdecDexLibraries.stamps(paths);
            var last = recent.get();
            if (last != null && last.owner().equals(owner) && last.libraries().equals(stamps)) {
                return Optional.of(last.preview());
            }
            var data = readAll(workspace);
            var files = workspace.dexInfos().stream().map(info -> data.get(info.entryName())).toList();
            var libraries = BdecDexLibraries.resolve(paths);
            var result = DexFrontend.assessClass(files, owner, libraries);
            if (result.status() == DexFrontend.Status.CANCELLED) {
                throw new CancellationException();
            }
            if (result.status() != DexFrontend.Status.CANDIDATE || result.preview().isEmpty()) {
                log.debug("原生 DEX 整类未通过引擎校验: {} {}", owner, result.status());
                return Optional.empty();
            }
            var preview = result.preview().orElseThrow();
            checkActive(workspace);
            var methods = DexDisassembly.methods(data.get(input.entryName()), owner);
            if (!matches(owner, preview, methods, files, libraries)
                    || !DexCandidateCompiler.verify(target, preview.source(), packages, paths, data)
                    || !stamps.equals(BdecDexLibraries.stamps(paths))) {
                log.debug("原生 DEX 整类未通过宿主校验: {}", owner);
                return Optional.empty();
            }
            checkActive(workspace);
            recent = new SoftReference<>(new Verified(owner, stamps, preview));
            return Optional.of(preview);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException | LinkageError failure) {
            checkActive(workspace);
            log.debug("原生 DEX 整类验证不可用: {}", owner, failure);
            return Optional.empty();
        }
    }

    // 一次只解压一份完整集合, 依赖缺失或重复时拒绝, 内存紧张时允许回收.
    private synchronized Map<String, byte[]> readAll(Workspace workspace) throws IOException {
        var cached = inputs.get();
        if (cached != null) {
            return cached;
        }
        var files = new HashMap<String, byte[]>();
        for (var info : workspace.dexInfos()) {
            checkActive(workspace);
            String owner = representatives.get(info.entryName());
            var input = owner == null ? null : workspace.dexInput(owner).orElse(null);
            if (input == null || !input.sha256().equals(info.sha256()) || files.containsKey(info.entryName())) {
                throw new IOException("DEX 依赖不完整: " + info.entryName());
            }
            byte[] bytes = input.source().read();
            // DexSource.readVerified 已完成内容摘要核验.
            if (bytes.length != info.size()) {
                throw new IOException("DEX 输入已变化: " + info.entryName());
            }
            files.put(info.entryName(), bytes);
        }
        var snapshot = Map.copyOf(files);
        inputs = new SoftReference<>(snapshot);
        return snapshot;
    }

    // d2j 独立解码全部方法. 不接受遗漏方法, 跨方法共用地址或越界行号.
    private static boolean matches(String owner, ClassPreview preview, Map<String, MethodFlow> methods,
                                   List<byte[]> files, DexClassPath libraries) {
        if (!methods.keySet().equals(preview.lines().keySet())
                || !methods.keySet().equals(preview.structural().keySet())) {
            return false;
        }
        long count = preview.source().lines().count();
        for (var entry : methods.entrySet()) {
            String key = entry.getKey();
            var flow = entry.getValue();
            var rows = preview.lines().get(key);
            var inferred = preview.structural().get(key);
            if (rows.size() != flow.instructions().size() || !rows.keySet().containsAll(inferred)) {
                return false;
            }
            int previous = -1;
            for (var instruction : flow.instructions()) {
                int pc = instruction.dexOffset();
                int line = rows.getOrDefault(pc, 0);
                if (pc <= previous || line < 1 || line > count) {
                    return false;
                }
                previous = pc;
            }
            // 整类行表不包含保护区, 另取引擎方法证据与独立解码器逐项核对.
            if (!flow.handlers().isEmpty()) {
                var fragment = DexFrontend.decompileWorkspace(files, owner, key, libraries).orElse(null);
                if (fragment == null || !fragment.structural().equals(inferred)
                        || !fragment.lines().keySet().equals(rows.keySet())
                        || !fragment.protections().stream().map(h -> new MethodFlow.Handler(h.start(), h.end(),
                                h.target(), h.type())).toList().equals(flow.handlers())) {
                    return false;
                }
            }
        }
        return true;
    }

    // 关闭或中断不是引擎失败, 禁止在此之后触发转换.
    private static void checkActive(Workspace workspace) {
        if (workspace.isClosed() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException();
        }
    }
}

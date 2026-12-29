package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.model.workspace.Workspace;

import com.bingbaihanji.bdec.BdecConfig;
import com.bingbaihanji.bdec.BdecEngine;
import com.bingbaihanji.bdec.BdecResult;
import com.bingbaihanji.bdec.decompiler.diagnostic.DiagnosticLevel;
import com.bingbaihanji.bdec.dex.DexFrontend;
import com.bingbaihanji.bdec.util.ClassNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/**
 * bdec 反编译引擎适配器
 *
 * <p>桥接 Soka {@link Decompiler} 接口与 bdec 的 {@link BdecEngine}.
 * 依赖类字节码通过 Soka {@link DecompilerContext} 解析.</p>
 *
 * @author bingbaihanji
 * @date 2026-08-17
 */
public final class BdecDecompiler implements DexDecompiler {

    // 引擎诊断不再被空监听器丢弃.
    private static final Logger log = LoggerFactory.getLogger(BdecDecompiler.class);

    /** 只供源码展示和导出使用. 依赖查找, 缓存和位置映射仍以原始内部名为键. */
    public static String sourceInternalName(String internalName) {
        return ClassNames.sourceInternalName(internalName);
    }

    /** 独立方法预览, 按可执行指令序号索引片段内的零基行. 不能用作整类 SourceMap. */
    public record MethodPreview(List<String> lines, List<Integer> rows, Set<Integer> structural) {
        /** 兼容只有精确位置的片段. */
        public MethodPreview(List<String> lines, List<Integer> rows) {
            this(lines, rows, Set.of());
        }

        /** structural 只存放结构推断的指令序号, 不用源码行号代替指令序号. */
        public MethodPreview {
            lines = List.copyOf(lines);
            rows = List.copyOf(rows);
            structural = Set.copyOf(structural);
        }

        /** 同一行可以关联多个块, 只要块内有真实来源即计为精确命中. */
        public boolean exactAt(int row, int start, int end) {
            for (int i = start; i < end; i++) {
                if (rows.get(i) == row && !structural.contains(i)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 两个解码器必须在每条指令的 code-unit 地址上达成一致. 否则只保留原图和 Smali. */
    public static Optional<MethodPreview> preview(byte[] dex, String owner, String name, MethodFlow flow) {
        return verified(owner, name, flow, () -> DexFrontend.decompile(dex, owner, name + flow.descriptor()));
    }

    /** CFG 使用已校验的主 DEX, 其他类经当前工作区索引按需读取, 不跨预览缓存字节. */
    public static Optional<MethodPreview> previewWorkspace(Workspace workspace, byte[] dex, String owner,
                                                          String name, MethodFlow flow) {
        if (!workspace.completeDexIndex()) {
            return Optional.empty();
        }
        return verified(owner, name, flow, () -> {
            var libraries = BdecDexLibraries.resolve(workspace.androidInfo());
            if (workspace.isClosed() || Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            if (workspace.dexInfos().size() <= 1) {
                var result = DexFrontend.decompileWorkspace(List.of(dex), owner, name + flow.descriptor(), libraries);
                return workspace.isClosed() ? Optional.empty() : result;
            }
            var source = workspace.dexInput(owner).orElseThrow(CancellationException::new);
            var loaded = new HashMap<String, byte[]>();
            loaded.put(source.entryName(), dex);
            var sizes = new HashMap<String, Long>();
            for (var info : workspace.dexInfos()) {
                if (sizes.put(info.entryName(), info.size()) != null) {
                    return Optional.empty();
                }
            }
            var result = DexFrontend.decompileIndexed(type -> workspace.dexInput(type).map(input ->
                    loaded.computeIfAbsent(input.entryName(), entry -> {
                        // 限制每次预览中的附加解压量. 超预算或读取失败时保留原始 CFG 和 Smali.
                        long size = sizes.getOrDefault(entry, -1L);
                        long total = loaded.values().stream().mapToLong(bytes -> bytes.length).sum();
                        if (size < 0 || size > 64L * 1024 * 1024 - (total - dex.length)) {
                            throw new IllegalArgumentException("DEX 依赖超过预览预算");
                        }
                        try {
                            byte[] bytes = input.source().read();
                            if (bytes.length != size) {
                                throw new IllegalArgumentException("DEX 依赖长度变化");
                            }
                            return bytes;
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    })), owner, name + flow.descriptor(), libraries);
            return workspace.isClosed() ? Optional.empty() : result;
        });
    }

    // 单文件和多文件预览共用逐指令校验, 不放宽异常表或共享行映射约束.
    private static Optional<MethodPreview> verified(String owner, String name, MethodFlow flow,
                                                     Supplier<Optional<DexFrontend.Preview>> decode) {
        if (flow.instructions().isEmpty() || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        try {
            return decode.get().flatMap(fragment -> {
                // 两侧独立解析的有序异常表必须逐项相同, 包括半开区间, 入口和 catch-all.
                var protections = fragment.protections().stream().map(h ->
                        new MethodFlow.Handler(h.start(), h.end(), h.target(), h.type())).toList();
                if (!protections.equals(flow.handlers()) || fragment.lines().size() != flow.instructions().size()) {
                    return Optional.empty();
                }
                var lines = fragment.source().lines().toList();
                var rows = new ArrayList<Integer>(flow.instructions().size());
                var structural = new HashSet<Integer>();
                var seen = new BitSet(lines.size());
                var paired = new BitSet(flow.instructions().size());
                int previous = -1;
                for (var instruction : flow.instructions()) {
                    int offset = instruction.dexOffset();
                    int row = fragment.lines().getOrDefault(offset, 0) - 1;
                    if (offset <= previous || row < 0 || row >= lines.size()) {
                        return Optional.empty();
                    }
                    int index = rows.size();
                    boolean result = instruction.opcode().startsWith("move-result");
                    if (fragment.structural().contains(offset)) {
                        // 合并的分配, 清理副本和跳板可共享锚点, 但不能冒充调用结果.
                        if (result) {
                            return Optional.empty();
                        }
                        structural.add(index);
                    } else if (seen.get(row)) {
                        // 仅允许同一基本块内相邻的生产者和对应结果共享精确行, 数组只能产生对象结果.
                        if (!result || rows.getLast() != row || structural.contains(index - 1)
                                || offset - previous != 3 || flow.transfers().containsKey(index - 1)
                                || !pairedResult(flow.instructions().get(index - 1).opcode(), instruction.opcode())) {
                            return Optional.empty();
                        }
                        paired.set(index);
                    } else if (result) {
                        return Optional.empty();
                    } else {
                        seen.set(row);
                    }
                    previous = offset;
                    rows.add(row);
                }
                if (!paired.isEmpty() && flow.transfers().values().stream().flatMap(List::stream)
                        .anyMatch(target -> paired.get(target.index()))) {
                    return Optional.empty();
                }
                for (var handler : protections) {
                    if (paired.get(handler.start()) || paired.get(handler.end()) || paired.get(handler.handler())) {
                        return Optional.empty();
                    }
                }
                return Optional.of(new MethodPreview(lines, rows, structural));
            });
        } catch (RuntimeException | LinkageError ex) {
            log.debug("忽略不可用的原生 DEX 方法预览: {}.{}", owner, name, ex);
            return Optional.empty();
        }
    }

    // filled-new-array 和 range 形式也使用隐式结果寄存器, 不能把 fill-array-data 当成结果生产者.
    private static boolean pairedResult(String producer, String result) {
        return producer.startsWith("invoke-") || result.equals("move-result-object")
                && (producer.equals("filled-new-array") || producer.equals("filled-new-array/range"));
    }

    /** 只有完整工作区中的已验证候选才能进入整类输出. 失败交由统一调度层处理. */
    @Override
    public String decompileDex(String path, DexDecompiler.Input input, DecompilerContext context) {
        return nativeClass(path, input, context).map(DexFrontend.ClassPreview::source)
                .orElse("// Decompile failed: native DEX class not verified");
    }

    /** 整类位置按原始签名隔离. 结构推断不能通过插件接口冒充精确来源. */
    @Override
    public Optional<DexDecompiler.SourceMap> sourceMap(String path, DexDecompiler.Input input,
                                                      DecompilerContext context) {
        String owner = DecompilerContext.normalizeInternalName(path);
        return nativeClass(path, input, context).map(preview -> {
            var positions = new ArrayList<DexDecompiler.Position>();
            preview.lines().forEach((key, rows) -> rows.forEach((offset, line) -> {
                if (!preview.structural().get(key).contains(offset)) {
                    positions.add(new DexDecompiler.Position(owner, key, offset, line - 1));
                }
            }));
            return new DexDecompiler.SourceMap(preview.source(), positions);
        });
    }

    // 绑定由宿主创建, 不使用插件参数或全局路径推测工作区.
    private static Optional<DexFrontend.ClassPreview> nativeClass(String path, DexDecompiler.Input input,
                                                                 DecompilerContext context) {
        Binding binding;
        synchronized (BINDINGS) {
            binding = BINDINGS.get(context);
        }
        if (binding == null) {
            return Optional.empty();
        }
        var workspace = binding.workspace().get();
        if (workspace == null || !binding.active()) {
            throw new CancellationException();
        }
        String owner = DecompilerContext.normalizeInternalName(path);
        var result = BdecDexClasses.assess(workspace, binding.revision(), binding.cache(), owner, input);
        if (!binding.active() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException();
        }
        return result;
    }

    private static final BdecSnapshots SNAPSHOTS = new BdecSnapshots();
    // 键是上下文本身而非路径, 避免关闭后同路径重新打开误命中. 值不强持有工作区.
    private static final Map<DecompilerContext, Binding> BINDINGS = new WeakHashMap<>();
    // 每代只登记一次释放回调, 不按浏览次数积累关闭任务.
    private static final Map<Object, Boolean> REGISTERED = new WeakHashMap<>();

    /** 在宿主创建上下文时绑定依赖代次, 不改变插件 SPI 或用户选项. */
    public static void bind(DecompilerContext context, Workspace workspace) {
        bind(context, workspace, true);
    }

    /** 严格引擎对比也需要完整工作区, 但不可读取或发布反编译快照. */
    public static void bind(DecompilerContext context, Workspace workspace, boolean cache) {
        if (!workspace.kind().isAndroid() || workspace.isClosed() || context == DecompilerContext.EMPTY) {
            return;
        }
        Object revision = workspace.dependencyRevision();
        synchronized (BINDINGS) {
            BINDINGS.put(context, new Binding(new WeakReference<>(workspace), revision, cache));
            if (REGISTERED.putIfAbsent(revision, true) == null) {
                workspace.registerCloseable(() -> invalidateRevision(revision));
            }
        }
    }

    /** 主动刷新时同时失效依赖此类的外层类快照, 不影响其他会话. */
    public static void invalidate(Workspace workspace) {
        invalidateRevision(workspace.dependencyRevision());
    }

    // 刷新和关闭同步丢弃原生 DEX 及转换后 JVM 快照.
    private static void invalidateRevision(Object revision) {
        BdecDexClasses.invalidate(revision);
        SNAPSHOTS.invalidate(revision);
    }

    /** 在加载前后检查代次, 防止输入切换或工作区关闭后重建旧代缓存. */
    private record Binding(WeakReference<Workspace> workspace, Object revision, boolean cache) {
        // 令牌与索引均不通过缓存反向持有工作区.
        boolean active() {
            var current = workspace.get();
            return current != null && !current.isClosed() && current.dependencyRevision() == revision;
        }
    }

    // 浏览和定位共享完整结果. 失败和部分源码只交给本次调用方.
    private static BdecResult snapshot(String type, byte[] bytes, DecompilerContext context) {
        Binding binding;
        synchronized (BINDINGS) {
            binding = BINDINGS.get(context);
        }
        if (binding == null || !binding.cache()) {
            return run(type, bytes, context, null);
        }
        if (!binding.active()) {
            throw new CancellationException("工作区依赖已失效");
        }
        try {
            var result = SNAPSHOTS.get(binding.revision(), type, bytes, context.options(),
                    () -> run(type, bytes, context, binding.workspace().get()));
            if (!binding.active() || Thread.currentThread().isInterrupted()) {
                throw new CancellationException("反编译快照已取消");
            }
            return result;
        } finally {
            if (!binding.active()) {
                SNAPSHOTS.invalidate(binding.revision());
            }
        }
    }

    // 保持字符串接口的错误头兼容.
    private static String failureOutput(String typeName, String reason) {
        return "// Bdec Error: " + typeName + "\n// "
                + (reason == null || reason.isBlank() ? "未知错误" : reason);
    }

    @Override
    public String decompile(String classFilePath, byte[] classBytes) {
        return decompileType(DecompilerContext.normalizeInternalName(classFilePath),
                classBytes, DecompilerContext.EMPTY);
    }

    @Override
    public String decompileType(String typeName, byte[] classBytes) {
        return decompileType(typeName, classBytes, DecompilerContext.EMPTY);
    }

    @Override
    public String decompile(String classFilePath, byte[] classBytes,
                            DecompilerContext context) {
        return decompileType(DecompilerContext.normalizeInternalName(classFilePath),
                classBytes, context);
    }

    @Override
    public String decompileType(String typeName, byte[] classBytes,
                                DecompilerContext context) {
        if (classBytes == null) {
            return failureOutput(typeName, "类字节码为空");
        }
        try {
            BdecResult result = snapshot(DecompilerContext.normalizeInternalName(typeName), classBytes, context);
            if (!result.success()) {
                Throwable cause = result.cause();
                String reason = cause != null && cause.getMessage() != null
                        ? cause.getMessage() : "反编译失败";
                return failureOutput(typeName, reason);
            }
            return result.decompiledCode();
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            String reason = e.getMessage() != null ? e.getMessage()
                    : e.getClass().getSimpleName();
            return failureOutput(typeName, reason);
        }
    }

    // 普通浏览和位置查询使用同一管线与依赖加载策略.
    private static BdecResult run(String typeName, byte[] classBytes, DecompilerContext context, Workspace workspace) {
        List<String> missing = new ArrayList<>();
        BdecConfig config = BdecConfig.builder().build();
        // 桥接依赖解析: Soka context → bdec classByteLoader
        var bdecCtx = new com.bingbaihanji.bdec.DecompileContext(
                config, name -> {
                    byte[] resolved = context.getClassBytes(name);
                    // DEX 转换超时可能被依赖提供器表示为 null, 不把这种部分结果写入任一级缓存.
                    if (resolved == null && workspace != null && workspace.findNodeByPath(
                            DecompilerContext.normalizeInternalName(name) + ".class") != null) {
                        missing.add(name.replace('\r', ' ').replace('\n', ' '));
                    }
                    return resolved;
                });
        // 报错的方法没有完整实现. SSA 优化回退等普通警告不应触发整类回退.
        BdecResult result = new BdecEngine(config, diagnostic -> {
            if (diagnostic.level() == DiagnosticLevel.ERROR) {
                String member = diagnostic.methodName() == null ? "" : "#" + diagnostic.methodName();
                missing.add((diagnostic.className() + member).replaceAll("[\\r\\n]", " "));
            }
            if (diagnostic.level() != DiagnosticLevel.INFO) {
                log.debug("bdec {} {} {}: {}", diagnostic.phase(), diagnostic.className(),
                        diagnostic.methodName(), diagnostic.message());
            }
        }).decompile(typeName, classBytes, bdecCtx);
        // 不可归约图经上下文报告, 不经过错误监听器. 保留伪代码供查看, 避免缓存或用于精确定位.
        for (String warning : result.warnings()) {
            if (warning.startsWith("irreducible cfg: ")) {
                missing.add(warning.replaceAll("[\\r\\n]", " "));
            }
        }
        if (result.success() && !missing.isEmpty()) {
            String source = "// Bdec partial: " + String.join(", ", missing) + "\n" + result.decompiledCode();
            return new BdecResult(true, source, null, result.warnings(), Map.of(), List.of());
        }
        return result;
    }

    /** 在外层类的最终文本中查询原始方法, 允许匿名类内联和同一条指令多次发射. */
    public static Optional<DexDecompiler.SourceMap> sourceMap(String path, DecompilerContext context, String owner,
                                                             String key, Map<Integer, Integer> dexOffsets) {
        if (dexOffsets.isEmpty() || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        String type = DecompilerContext.normalizeInternalName(path);
        byte[] bytes = context.getClassBytes(type);
        if (bytes == null) {
            return Optional.empty();
        }
        var result = snapshot(type, bytes, context);
        if (!result.success() || Thread.currentThread().isInterrupted() || result.positions().isEmpty()) {
            return Optional.empty();
        }
        var positions = new ArrayList<DexDecompiler.Position>();
        for (var position : result.positions()) {
            if (owner.equals(position.owner()) && key.equals(position.method())) {
                Integer offset = dexOffsets.get(position.offset());
                if (offset != null && position.line() > 0) {
                    positions.add(new DexDecompiler.Position(owner, key, offset, position.line() - 1));
                }
            }
        }
        // 同一条 DEX 调用可以同时生成 invoke 和 store, 同一源码行只保留一对位置.
        return positions.isEmpty() ? Optional.empty()
                : Optional.of(new DexDecompiler.SourceMap(result.decompiledCode(),
                        positions.stream().distinct().toList()));
    }

    @Override
    public DecompilerTypeEnum getType() {
        return DecompilerTypeEnum.BDEC;
    }

    @Override
    public String getName() {
        return "bdec";
    }
}

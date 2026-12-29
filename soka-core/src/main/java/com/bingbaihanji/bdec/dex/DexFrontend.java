package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.emit.ExpressionEmitter;
import com.bingbaihanji.bdec.emit.IndentWriter;
import com.bingbaihanji.bdec.emit.StatementEmitter;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.dex.DexDiagnostic.Reason;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Function;

/** 原生 DEX 方法前端. 直接读取 code_item, 不转换为 class, 不与 JVM 偏移混用. */
public final class DexFrontend {
    // 禁止实例化.
    private DexFrontend() {
        throw new AssertionError();
    }

    /** 原始异常表按指令序号表示, end 不含尾, type 为内部名或 null. */
    public record Protection(int start, int end, int target, String type) {}

    /** 方法片段和从 DEX 代码单元偏移到片段内行号的映射. 行号从 1 开始. */
    public record Preview(String source, Map<Integer, Integer> lines, Set<Integer> structural,
                          List<Protection> protections) {
        /** 普通方法只有精确位置, 不含异常区间. */
        public Preview(String source, Map<Integer, Integer> lines) {
            this(source, lines, Set.of(), List.of());
        }

        /** 固化映射, 不保留输入字节或中间模型. */
        public Preview {
            lines = Map.copyOf(lines);
            // structural 只标记被结构化消除的 code-unit, 不作为精确指令来源.
            structural = Set.copyOf(structural);
            protections = List.copyOf(protections);
            if (!lines.keySet().containsAll(structural)) {
                throw new IllegalArgumentException();
            }
        }
    }

    /** 按内部名和完整原型解码. 一般整数控制流和精确类型直线方法独立验证, 不互相猜测. */
    public static Optional<Preview> decompile(byte[] dex, String owner, String key) {
        if (key == null || key.length() > 4096 || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        return DexCodeReader.read(dex, owner, key)
                .flatMap(code -> decodeMethod(code, owner, key, new DexWorkspace(List.of(dex))));
    }

    /** 跨 DEX 预览, 同名类重复或依赖无法证明时不输出猜测的源码. */
    public static Optional<Preview> decompileWorkspace(List<byte[]> files, String owner, String key) {
        return decompileWorkspace(files, owner, key, DexClassPath.empty());
    }

    /** 以调用方提供的只读平台和依赖声明补充工作区, 不加载目标代码. */
    public static Optional<Preview> decompileWorkspace(List<byte[]> files, String owner, String key,
                                                        DexClassPath libraries) {
        return diagnoseWorkspace(files, owner, key, libraries).preview();
    }

    /** 在原有解码和发布校验过程中记录拒绝阶段, 不重试或发布未校验的部分源码. */
    public static DexDiagnostic diagnoseWorkspace(List<byte[]> files, String owner, String key,
                                                   DexClassPath libraries) {
        if (libraries == null || files == null || files.isEmpty() || files.size() > 64
                || files.stream().anyMatch(java.util.Objects::isNull)) {
            return new DexDiagnostic(Optional.empty(), Reason.INVALID_INPUT);
        }
        return preview(new DexWorkspace(files, libraries), owner, key);
    }

    /**
     * 已有完整唯一类索引时按内部名延迟取 DEX. 无此保证时应使用 decompileWorkspace 做全量查重.
     * 缺失类返回空, 读取错误须抛出异常, 不能将损坏的依赖当成外部 API.
     */
    public static Optional<Preview> decompileIndexed(Function<String, Optional<byte[]>> index, String owner, String key) {
        return decompileIndexed(index, owner, key, DexClassPath.empty());
    }

    /** 使用工作区唯一索引, 当前 DEX 定义优先于外部声明. */
    public static Optional<Preview> decompileIndexed(Function<String, Optional<byte[]>> index, String owner,
                                                      String key, DexClassPath libraries) {
        return index == null || libraries == null ? Optional.empty()
                : preview(new DexWorkspace(index, libraries), owner, key).preview();
    }

    // 不把工作区或原始字节保存在返回值中.
    private static DexDiagnostic preview(DexWorkspace workspace, String owner, String key) {
        var progress = new DexDiagnostic.Progress();
        if (key == null || key.length() > 4096 || key.indexOf('(') <= 0 || owner == null || owner.length() > 512
                || owner.isEmpty() || Thread.currentThread().isInterrupted()) {
            return progress.finish(Optional.empty());
        }
        try {
            progress.stage = Reason.CLASS_UNAVAILABLE;
            var definition = workspace.definition(owner);
            if (definition.isEmpty()) {
                return progress.finish(Optional.empty());
            }
            progress.stage = Reason.METHOD_UNAVAILABLE;
            var code = definition.get().read(owner, key, progress);
            if (code.isEmpty()) {
                return progress.finish(Optional.empty());
            }
            if (DexCallbackReplay.needsBindings(owner, code.get())) {
                progress.stage = Reason.CAPTURE_SCOPE;
                return progress.finish(DexCallbackReplay.preview(workspace, owner, key));
            }
            var result = decodeMethod(code.get(), owner, key, workspace, progress);
            if (result.isEmpty()) {
                // 只在真实入口已读取且未发布时分类. 命中访问器别名的成功预览保持不变.
                if (key.startsWith("<init>(") && definition.get().enclosingMethod(owner).isPresent()) {
                    progress.stage = Reason.ANONYMOUS_CONSTRUCTOR;
                } else if ((code.get().accessFlags() & AccessFlags.ACC_SYNTHETIC) != 0) {
                    progress.stage = Reason.SYNTHETIC;
                }
            }
            return progress.finish(result);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            return progress.finish(Optional.empty());
        }
    }

    // 无 DEX 上下文的受控指令仅使用已提供的声明.
    static Optional<Preview> decodeMethod(DexCode code, String owner, String key) {
        return decodeMethod(code, owner, key, new DexWorkspace(List.of()));
    }

    // 原始签名贯穿两种方法路径, 不使用短名称推测重载.
    static Optional<Preview> decodeMethod(DexCode code, String owner, String key, DexWorkspace workspace) {
        return decodeMethod(code, owner, key, workspace, new DexDiagnostic.Progress());
    }

    private static Optional<Preview> decodeMethod(DexCode code, String owner, String key, DexWorkspace workspace,
                                                   DexDiagnostic.Progress progress) {
        try {
            progress.stage = Reason.METHOD_FLAGS;
            var analysis = new DexMethodAnalysis(code);
            var preview = render(analysis, owner, key, workspace, progress);
            if (preview.isPresent()) {
                progress.stage = Reason.PUBLICATION;
                DexPreviewVerifier.verify(analysis, preview.get());
                progress.stage = Reason.EXTERNAL_MEMBER;
                workspace.verifyExternal(code, owner, preview.get().lines().keySet());
            }
            return preview;
        } catch (IllegalArgumentException | IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            return Optional.empty();
        }
    }

    // 两条生成路径共享发布前的外部声明校验, 不把指令操作数当成调用点.
    private static Optional<Preview> render(DexMethodAnalysis analysis, String owner, String key, DexWorkspace workspace,
                                             DexDiagnostic.Progress progress) {
        var code = analysis.code;
        int split = key.indexOf('(');
        String name = key.substring(0, split);
        int flags = code.accessFlags();
        if (code.inputs() > 255 || DexConstructorBridge.hasMarker(key)) {
            return Optional.empty();
        }
        String descriptor = key.substring(split);
        if (DexNestAccessor.matches(name)) {
            String alias = workspace.accessorName(owner, name, descriptor, flags);
            return DexTypedMethod.emit(analysis, owner, alias, descriptor, workspace, progress);
        }
        DexMethodFlags.validate(flags, name, descriptor);
        if (DexMethodFlags.declaredSynchronized(flags)) {
            var body = DexMethodFlags.synchronizedBody(analysis, owner, descriptor, workspace);
            return renderBody(body.analysis(), owner, name, descriptor, workspace, progress).map(body::restore);
        }
        return renderBody(analysis, owner, name, descriptor, workspace, progress);
    }

    // 同步外壳只在入口核准一次, 两条路径均使用已经转换为 Java 语义的标志.
    private static Optional<Preview> renderBody(DexMethodAnalysis analysis, String owner, String name,
                                                String descriptor, DexWorkspace workspace,
                                                DexDiagnostic.Progress progress) {
        var code = analysis.code;
        if (workspace.inCallback() || !descriptor.matches("\\(I*\\)I")) {
            return DexTypedMethod.emit(analysis, owner, name, descriptor, workspace, progress);
        }
        progress.stage = Reason.INTEGER_FLOW;
        var original = renderInteger(analysis, owner, name, descriptor);
        if (original.isPresent() || code.types().isEmpty() && code.fieldRefs().isEmpty() && code.fields().isEmpty()
                && code.methods().isEmpty()) {
            return original;
        }
        // 保留既有整数路径. 只按指令边界识别需要类型化求值的对象字段和静态访问, 类型检查或数组构造.
        short[] words = code.units();
        for (var node : analysis.graph().nodes()) {
            int op = words[node.pc()] & 255;
            // 仅为对象字段开启额外路径. 数组元素仍须通过已有的数组类型和转换校验.
            var field = op == 0x54 ? code.fieldRefs().get(Short.toUnsignedInt(words[node.pc() + 1])) : null;
            if (op == 0x1f || op == 0x20 || DexFilledArray.supports(op) || op >= 0x60 && op <= 0x6d
                    || field != null && field.descriptor().startsWith("L")
                    || DexInvokeDecoder.isSuper(op) || op == 0x6e || op == 0x74) {
                return DexTypedMethod.emit(analysis, owner, name, descriptor, workspace, progress);
            }
        }
        return Optional.empty();
    }

    // 整数专用 AST 和异常结构化.
    private static Optional<Preview> renderInteger(DexMethodAnalysis analysis, String owner, String name,
                                                   String descriptor) {
        var code = analysis.code;
        // 整数 AST 尚不能表达 throws 声明, 不能悄悄丢弃.
        if (!code.exceptions().isEmpty() || !code.signature().isEmpty()) {
            return Optional.empty();
        }
        // 原型已经限定为 (I*)I, 每个形参恰好占一个字符.
        String[] names = new String[descriptor.length() - 3];
        Arrays.setAll(names, i -> "p" + i);
        if (!code.handlers().isEmpty() || !code.types().isEmpty()) {
            // 优先保留既有已验证方案. 新结构必须独立消费完整 CFG, 不拼接失败路径的部分源码.
            var original = DexProtectedEmitter.emit(analysis, owner, name, names);
            if (original.isPresent() || code.handlers().stream().noneMatch(h -> h.type() == null)) {
                return original;
            }
            return code.handlers().stream().allMatch(h -> h.type() == null)
                    ? DexLoopFinally.emit(analysis, owner, name, names)
                    : DexCatchFinally.emit(analysis, owner, name, names);
        }
        return DexRegisterIr.decode(code, names, owner)
                .flatMap(program -> emit(code.accessFlags(), name, names, program));
    }

    /** 整类候选, 方法签名隔离同一 code-unit 地址. 行号从 1 开始. */
    public record ClassPreview(String source, Map<String, Map<Integer, Integer>> lines,
                               Map<String, Set<Integer>> structural) {
        public ClassPreview {
            var rows = new HashMap<String, Map<Integer, Integer>>();
            lines.forEach((key, value) -> rows.put(key, Map.copyOf(value)));
            var inferred = new HashMap<String, Set<Integer>>();
            structural.forEach((key, value) -> inferred.put(key, Set.copyOf(value)));
            lines = Map.copyOf(rows);
            structural = Map.copyOf(inferred);
        }
    }

    /** 候选不是整类接管许可. 仍需宿主对照独立解码器及复编结果. */
    public enum Status { CANDIDATE, NOT_FOUND, DUPLICATE, INVALID_INPUT, UNSUPPORTED_CLASS, UNSUPPORTED_METHOD, CANCELLED }

    /** 不包含原始输入和中间模型, 失败时不发布部分源码. */
    public record Assessment(Status status, Optional<ClassPreview> preview, List<String> unsupported) {
        public Assessment {
            unsupported = List.copyOf(unsupported);
        }
    }

    /** 每次只使用调用方指定的 DEX 集合, 不跨工作区缓存或解析同名类. */
    public static Assessment assessClass(List<byte[]> dexFiles, String owner) {
        return assessClass(dexFiles, owner, DexClassPath.empty());
    }

    /** 评估整类时所有方法必须使用同一组平台声明. */
    public static Assessment assessClass(List<byte[]> dexFiles, String owner, DexClassPath libraries) {
        return DexClassLayout.assess(dexFiles, owner, libraries);
    }

    // 精确映射只来自有来源的原始指令, 合成分支赋值不计入.
    static Optional<Preview> emit(int flags, String name, String[] names, DexRegisterIr.Program program) {
        var offsets = program.offsets();
        var types = new JavaType[names.length];
        Arrays.fill(types, JavaType.INT);
        var body = DexMethodAst.body(program);
        if (body.isEmpty() || !DexEffectVerifier.matches(program, body.get())) {
            return Optional.empty();
        }
        var method = new MethodDeclaration(flags, name, JavaType.INT, names, types, body.get());
        var writer = new IndentWriter();
        var emitter = new StatementEmitter(writer, new ExpressionEmitter(writer), "");
        emitter.emit(method);
        var lines = new HashMap<Integer, Integer>();
        emitter.lineMapping().forEach((line, offset) -> lines.put(offset, line));
        // 调用与结果写回共用一行, 不能为 move-result 虚构第二次求值.
        var steps = switch (program) {
            case DexRegisterIr.Sequence sequence -> sequence.steps().stream();
            case DexFlowIr flow -> flow.steps();
            case DexSwitchIr ignored -> java.util.stream.Stream.<DexRegisterIr.Step>empty();
        };
        for (var step : steps.filter(s -> s.resultPc() >= 0).toList()) {
            Integer line = lines.get(step.instruction().sourceOffset());
            if (line == null || lines.putIfAbsent(step.resultPc(), line) != null) {
                return Optional.empty();
            }
        }
        if (lines.size() != offsets.size() || !lines.keySet().containsAll(offsets)) {
            return Optional.empty();
        }
        return Optional.of(new Preview(writer.toString(), lines));
    }
}

package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.emit.ExpressionEmitter;
import com.bingbaihanji.bdec.emit.IndentWriter;
import com.bingbaihanji.bdec.emit.StatementEmitter;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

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

    /** 按内部名和完整方法签名解码. 只支持整数参数和整数返回的可验证控制流方法, 不支持时拒绝整个方法. */
    public static Optional<Preview> decompile(byte[] dex, String owner, String key) {
        if (key == null || key.length() > 65535 || !key.endsWith(")I") || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        int split = key.indexOf('(');
        if (split <= 0 || split >= key.length() - 2 || key.length() - split - 3 > 255) {
            return Optional.empty();
        }
        String name = key.substring(0, split);
        String params = key.substring(split + 1, key.length() - 2);
        if (!DexTypes.validName(name)
                || !params.chars().allMatch(c -> c == 'I')) {
            return Optional.empty();
        }
        return DexCodeReader.read(dex, owner, key).flatMap(code -> {
            int flags = code.accessFlags();
            // 拒绝无法逐项表达的 DEX 修饰符, 特别是 declared-synchronized.
            int supported = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_PROTECTED | AccessFlags.ACC_PRIVATE
                    | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL;
            if ((flags & ~supported) != 0 || Integer.bitCount(flags & 7) > 1 || code.inputs() > 255) {
                return Optional.empty();
            }
            String[] names = new String[params.length()];
            Arrays.setAll(names, i -> "p" + i);
            if (!code.handlers().isEmpty() || !code.types().isEmpty()) {
                return DexProtectedEmitter.emit(code, owner, name, names);
            }
            return DexRegisterIr.decode(code, names, owner).flatMap(program -> emit(flags, name, names, program));
        });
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

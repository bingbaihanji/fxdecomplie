package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.emit.ExpressionEmitter;
import com.bingbaihanji.bdec.emit.IndentWriter;
import com.bingbaihanji.bdec.emit.StatementEmitter;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import javax.lang.model.SourceVersion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 原生 DEX 方法前端. 直接读取 code_item, 不转换为 class, 不与 JVM 偏移混用. */
public final class DexFrontend {
    // 禁止实例化.
    private DexFrontend() {
        throw new AssertionError();
    }

    /** 方法片段和从 DEX 代码单元偏移到片段内行号的映射. 行号从 1 开始. */
    public record Preview(String source, Map<Integer, Integer> lines) {
        /** 固化映射, 不保留输入字节或中间模型. */
        public Preview {
            lines = Map.copyOf(lines);
        }
    }

    /** 按内部名和完整方法签名解码. 只支持整数参数和整数返回的直线方法, 不支持时拒绝整个方法. */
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
        if (!SourceVersion.isIdentifier(name) || SourceVersion.isKeyword(name)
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
            return DexRegisterIr.decode(code, names).flatMap(steps -> emit(flags, name, names, steps));
        });
    }

    // 每条支持的指令独立发射一条语句, 不内联也不删除未消费的赋值.
    private static Optional<Preview> emit(int flags, String name, String[] names, List<DexRegisterIr.Step> steps) {
        var statements = new ArrayList<Statement>(steps.size());
        for (var step : steps) {
            var ir = step.instruction();
            var args = ir.operands();
            Expression value = expression(args.getFirst());
            if (step.operator() != null) {
                value = new BinExpr(step.operator(), value, expression(args.getLast()));
            }
            Statement statement = ir.opcode() == IrOpcode.RETURN ? new ReturnStatement(value)
                    : new VariableDeclaration(JavaType.INT, ((Variable) ir.resultValue()).name(), value);
            statement.setSourceOffset(ir.sourceOffset());
            statements.add(statement);
        }
        var types = new JavaType[names.length];
        Arrays.fill(types, JavaType.INT);
        var method = new MethodDeclaration(flags, name, JavaType.INT, names, types, new BlockStatement(statements));
        var writer = new IndentWriter();
        var emitter = new StatementEmitter(writer, new ExpressionEmitter(writer), "");
        emitter.emit(method);
        var lines = new HashMap<Integer, Integer>();
        emitter.lineMapping().forEach((line, offset) -> lines.put(offset, line));
        if (lines.size() != steps.size()
                || steps.stream().anyMatch(s -> !lines.containsKey(s.instruction().sourceOffset()))) {
            return Optional.empty();
        }
        return Optional.of(new Preview(writer.toString(), lines));
    }

    // 本前端只建立已定义的整数变量和 32 位常量, 不允许生成占位操作数.
    private static Expression expression(Value value) {
        return switch (value) {
            case Variable variable -> new VarExpr(variable.name());
            case ConstantValue constant -> new LitExpr(constant.value(), constant.type());
            default -> throw new IllegalStateException("非整数 DEX 操作数");
        };
    }
}

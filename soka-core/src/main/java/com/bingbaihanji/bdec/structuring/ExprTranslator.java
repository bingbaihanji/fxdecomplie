package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.BinaryOperator;
import com.bingbaihanji.bdec.ast.expr.CastExpr;
import com.bingbaihanji.bdec.ast.expr.CondExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InstanceOfExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.UnaryOperator;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.ThrowStatement;
import com.bingbaihanji.bdec.bytecode.model.Instruction;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.semantic.SemanticTag;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 指令 → AST 表达式/语句翻译器(从 BlockReducer 拆分).
 *
 * <p>把单条 {@link IrInstruction} 翻译为 AST:副作用指令(STORE/RETURN/THROW/
 * INVOKE 等)成为语句,中间值指令(LOAD/CONST/BINARY/CAST 等)经
 * {@code InstructionRef} 链解析为表达式树.依赖的归约状态(表达式翻译,
 * 作用域追踪,PHI 分支上下文,NEW 合并等)全部经 {@link ReducerOps} 回调
 * {@link BlockReducer},翻译逻辑与归约状态解耦.</p>
 */
public final class ExprTranslator {

    /** 归约器回调(BlockReducer 实现). */
    private final ReducerOps ops;

    // 同一个 DEX 寄存器可能同时用作计数值和布尔标志, 仅在布尔消费点转换.
    private Expression booleanSource(Expression expression, Value value) {
        if (expression instanceof VarExpr && value instanceof Variable v && JavaType.INT.equals(v.type())
                && !StatementUtils.isBooleanValue(v) && !ops.isVarInBooleanContext(v)) {
            return new BinExpr(BinaryOperator.NE, expression, new LitExpr(0, JavaType.INT));
        }
        return ExprCleanup.coerceBooleanLiterals(expression);
    }

    // JVM 和 DEX 共用整数栈/寄存器, Java 源码必须显式转换, 保留窄类型重载选择.
    private static Expression numericBoolean(Expression value, JavaType target) {
        var number = new CondExpr(value, new LitExpr(1, JavaType.INT), new LitExpr(0, JavaType.INT));
        return switch (target.kind()) {
            case INT -> number;
            case BYTE, SHORT, CHAR -> new CastExpr(target, number);
            default -> value;
        };
    }

    // 以条件指令和操作数序号为键, 不按变量名匹配其他语句中的读操作.
    private final Map<Integer, Map<Integer, Update>> conditionUpdates = new HashMap<>();

    /** 条件中一次对局部变量的读写及其原始 IINC 地址. */
    private record Update(Variable variable, UnaryOperator operator, int offset) { }

    // 绑定当前方法的归约上下文.
    public ExprTranslator(ReducerOps ops) {
        this.ops = ops;
    }

    // 在归约前匹配条件的直接操作数. LOAD 旧版本后更新是后置, 更新后 LOAD 新版本是前置.
    void indexConditionUpdates() {
        conditionUpdates.clear();
        var ir = ops.currentIr();
        for (var block : ir.controlFlowGraph().blocks()) {
            if (!block.endsWithConditionalJump()) {
                continue;
            }
            var code = ir.instructionsOf(block);
            if (code.isEmpty() || code.getLast().opcode() != IrOpcode.CONDITION) {
                continue;
            }
            var test = code.getLast();
            var raw = block.instructions();
            int cursor = raw.size() - 2;
            for (int i = code.size() - 2; i >= 0; i--) {
                var inc = code.get(i);
                // 右操作数可能含数组长度, 取字段或算术表达式. 不跨越独立语句搬移副作用.
                if (!StatementUtils.isStatementRoot(inc)) {
                    continue;
                }
                if (inc.opcode() != IrOpcode.INC || inc.operands().size() != 3
                        || !(inc.operands().get(0) instanceof Variable before)
                        || !(inc.operands().get(1) instanceof Variable after) || before.slot() != after.slot()
                        || !(inc.operands().get(2) instanceof ConstantValue delta)
                        || !(delta.value() instanceof Integer step) || step != 1 && step != -1) {
                    break;
                }
                // SSA 清理后 LOAD 可能不在 IR 中, 同时核对原始指令位置和条件实际读取的变量版本.
                while (cursor >= 0 && raw.get(cursor).offset() > inc.sourceOffset()) {
                    cursor--;
                }
                if (cursor < 0 || raw.get(cursor).offset() != inc.sourceOffset()) {
                    break;
                }
                boolean post = cursor > 0 && loads(raw.get(cursor - 1), before) && test.operands().contains(before);
                if (!post && !loads(raw.get(cursor + 1), after)) {
                    break;
                }
                var value = post ? before : after;
                int operand = test.operands().indexOf(value);
                if (operand < 0 || operand != test.operands().lastIndexOf(value)) {
                    break;
                }
                var operator = post ? (step == 1 ? UnaryOperator.POST_INC : UnaryOperator.POST_DEC)
                        : (step == 1 ? UnaryOperator.PRE_INC : UnaryOperator.PRE_DEC);
                var updates = conditionUpdates.computeIfAbsent(test.id(), _ -> new HashMap<>());
                if (updates.putIfAbsent(operand, new Update(before, operator, inc.sourceOffset())) != null) {
                    break;
                }
                ops.registerSkippedInstruction(inc.id());
            }
        }
    }

    // 同槽不同版本代表读写顺序不同, 不能互换.
    private static boolean loads(Instruction instruction, Variable value) {
        return instruction.mnemonic().startsWith("iload") && instruction.varIndex() == value.slot();
    }

    // 把自增减指令的来源交给实际执行更新的条件表达式, 包括循环退出前的最后一次测试.
    private Expression conditionOperand(IrInstruction condition, int index) {
        var updates = conditionUpdates.get(condition.id());
        var update = updates == null ? null : updates.get(index);
        if (update == null) {
            return ops.valueToExpr(condition.operands().get(index));
        }
        var result = new UnExpr(update.operator(), ops.varToExpr(update.variable()));
        result.setOrigins(StatementUtils.origins(ops.currentIr(), update.offset()));
        return result;
    }

    /**
     * 将单条 IR 指令翻译为 AST 语句.
     *
     * <ul>
     *   <li>MONITOR_ENTER/EXIT 由 SynchronizedRecognizer → SynchronizedStatement 处理</li>
     *   <li>RETURN:对 <clinit> 抑制 "return;"(JVM 伪影)</li>
     *   <li>THROW:必要时引入临时变量声明</li>
     *   <li>STORE:首个定义版本 emit "Type name = value;",后续转为赋值</li>
     * </ul>
     */
    public Statement translateStmt(IrInstruction insn) {
        return switch (insn.opcode()) {
            // 入口仅占位, 归约完分支后由保护区统一填充同步体.
            case MONITOR_ENTER -> SynchronizedTranslator.header(ops, insn);
            case MONITOR_EXIT -> null;
            case RETURN -> {
                if (insn.operands().isEmpty()) {
                    // 静态初始化器(<clinit>)不应输出 "return;" ——
                    // 它只是 JVM 伪影,不是合法的 Java 源码.
                    if (ops.currentIr() != null && "<clinit>".equals(ops.currentIr().method().name())) {
                        yield null;
                    }
                    yield new ReturnStatement(null);
                } else {
                    com.bingbaihanji.bdec.ir.Value retValue = insn.operands().getFirst();
                    Expression retVal = ops.valueToExpr(retValue);
                    // 目标类型绑定的菱形推断(return 场景):方法返回类型带泛型实参
                    // 时置菱形标志(如 return new HashMap<>();)
                    retVal = ExprCleanup.markTargetDiamond(retVal, ops.genericMethodReturnType());
                    // 泛型返回强转:声明返回类型携带类型变量而返回值是擦除的 Object
                    // 时插入 (V) 强转(如 return array[...] 对 V get() → (V) array[...])
                    retVal = ExprCleanup.applyGenericReturnCast(retVal,
                            ops.genericMethodReturnType(),
                            retValue != null ? retValue.type() : null);
                    // 应用语义注解中的布尔折叠
                    retVal = AstCleanup.applyBooleanAnnotation(insn, retVal);
                    // 对 boolean 返回方法,将整数字面量转为布尔值
                    //(PHI 解析后的值可能跳过了注解)
                    if (ops.currentMethodReturnsBoolean()) {
                        retVal = ExprCleanup.coerceBooleanLiterals(retVal);
                    }
                    yield new ReturnStatement(retVal);
                }
            }
            // 异常值由 catch 参数或实际 STORE 绑定, throw 本身不创建局部变量.
            case THROW -> new ThrowStatement(translateExpr(insn));
            case STORE -> {
                // 只剥离已配对的锁副本和释放处理器的异常槽, 不按 varN 名称删除业务变量.
                if (insn.hasTag(SemanticTag.SYNCHRONIZED_BLOCK)) {
                    yield null;
                }
                // 合成异常占位符(slot < 0):handler 入口由 JVM 隐式压栈的
                // 异常对象. catch 子句的变量已由 catch 声明绑定,
                // 此 STORE 不产生语句.
                if (insn.operands().size() >= 2
                        && insn.operands().get(1) instanceof Variable sv && sv.slot() < 0) {
                    yield null;
                }
                // 对每个逻辑变量的首次存储产生 "Type name = value;".
                // 同时使用 slot+version:任意 slot 上的 version 1 总是首个局部变量定义
                //(version 0 = 参数).同时使用按作用域的追踪,
                // 使相同 slot 上不同分支体的临时变量各自获得独立的声明.
                Value target = insn.operands().getFirst();
                // 排除参数(已在方法签名中声明)与 this 接收者.
                // 注意不能用 slot() != 0 排除 this:静态方法里首个局部变量
                // 同样落在 slot 0,会被误跳过声明,导致 SourceCleanup 用
                // "int var = 0" 兜底(类型推断失效的根因).
                if (target instanceof Variable v && !v.isParameter()
                        && !"this".equals(v.name())) {
                    String declName = v.name();
                    // 名称未在任意外层/当前作用域声明时才是首次定义;
                    // 已被提升声明(如 if 前的无初值声明)或重新赋值时转为普通赋值.
                    boolean isFirstDef = ops.tryDeclareVar(declName);
                    if (isFirstDef) {
                        Value source = insn.operands().size() > 1
                                ? insn.operands().get(1) : null;
                        Expression rhs = source != null
                                ? ops.valueToExpr(source) : null;
                        // 声明类型:JVM 将 boolean 存为 int 0/1,变量类型可能是 INT;
                        // 若初始化式为布尔表达式(如 boolean r = a && b 的短路合并),
                        // 声明须重标为 boolean,否则 "int r = a && b" 无法编译.
                        JavaType declType = v.genericType() != null
                                ? v.genericType() : v.type();
                        // 通配符不能作声明类型(? extends V x 非法)→ 用边界(V),
                        // 值本身经下方 applyGenericDeclCast 强转.
                        declType = ExprCleanup.wildcardBound(declType);
                        if (rhs instanceof LitExpr literal && literal.value() == null && v.genericType() == null
                                && "java/lang/Object".equals(declType.internalName()) && v.name().startsWith("var")) {
                            declType = spillType(v, declType);
                        }
                        if (declType.kind() == TypeKind.INT
                                && (ExprCleanup.isBooleanExpression(rhs)
                                || ops.isVarInBooleanContext(v))) {
                            declType = JavaType.BOOLEAN;
                        }
                        if (declType.kind() == TypeKind.BOOLEAN) {
                            // 布尔上下文中 int 0/1(含三元分支)转布尔字面量,
                            // 否则 "boolean x = 0" / "cond ? 0 : 1" 无法编译.
                            rhs = booleanSource(rhs, source);
                        }
                        // 泛型声明强转:声明类型为类型变量/泛型而被存值是通配符
                        // 或擦除 Object 时插入 (V)(如 V newValue = function.apply(...)
                        // 的 apply 返回 ? extends V → (V) function.apply(...))
                        if (source != null) {
                            rhs = ExprCleanup.applyGenericDeclCast(rhs, source.type(), declType);
                        }
                        // 局部变量上的 JSR-308 类型注解(0x40):渲染后按
                        // 类型路径分组附加到声明(如 "@A String x")
                        yield new com.bingbaihanji.bdec.ast.stmt.VariableDeclaration(
                                declType, declName, ExprCleanup.markTargetDiamond(rhs, declType),
                                ExprCleanup.renderVarTypeAnnotations(v));
                    }
                }
                Expression e = translateExpr(insn);
                yield e != null ? new ExpressionStatement(e) : null;
            }
            default -> {
                Expression e = translateExpr(insn);
                yield e != null ? new ExpressionStatement(e) : null;
            }
        };
    }

    // D8 生成的 $$ExternalSynthetic... 是顶层类名, 不能按嵌套类截断.
    private static int nestedSeparator(String simple) {
        return simple.contains("$$ExternalSynthetic") ? -1 : simple.lastIndexOf('$');
    }

    // 无调试表的异常路径会先把引用槽清零. 后续赋值均为同一引用类型时恢复该类型.
    private JavaType spillType(Variable variable, JavaType fallback) {
        JavaType found = null;
        for (var insn : ops.currentIr().instructions()) {
            if (insn.opcode() != IrOpcode.STORE || insn.operands().size() != 2
                    || !(insn.operands().getFirst() instanceof Variable target)
                    || target.slot() != variable.slot() || !target.name().equals(variable.name())) {
                continue;
            }
            Value source = insn.operands().getLast();
            if (source instanceof InstructionRef ref && ref.instruction().opcode() == IrOpcode.CONST
                    && ref.instruction().operands().getFirst() instanceof ConstantValue cv && cv.value() == null) {
                continue;
            }
            if (source.type() == null || source.type().kind() != TypeKind.CLASS
                    || found != null && !found.equals(source.type())) {
                return fallback;
            }
            found = source.type();
        }
        return found != null ? found : fallback;
    }

    /** 是否为 Number/包装类拆箱方法名. */
    private static boolean isNumberUnboxMethod(String name) {
        return "doubleValue".equals(name) || "floatValue".equals(name)
                || "intValue".equals(name) || "longValue".equals(name)
                || "shortValue".equals(name) || "byteValue".equals(name);
    }

    /**
     * 将单条 IR 指令翻译为 AST 表达式.
     *
     * <p>涵盖所有 IR 操作码类型的表达式翻译:CONST,LOAD,STORE(→赋值),
     * FIELD_LOAD,FIELD_STORE(→字段赋值),BINARY,COMPARE,CONDITION,
     * UNARY,INVOKE(含 INDY 的 lambda 翻译),CAST,NEW,NEW_ARRAY,
     * INSTANCE_OF,ARRAY_LOAD,ARRAY_STORE,ARRAY_LENGTH,INC,THROW,PHI 等.
     */
    public Expression translateExpr(IrInstruction insn) {
        Expression result = buildExpression(insn);
        // PHI 和栈占位没有物理指令. THROW 复用被抛表达式, 其自身由语句记录.
        if (result == null || insn.opcode() == IrOpcode.PHI || insn.opcode() == IrOpcode.THROW
                || insn.opcode() == IrOpcode.STACK_LOAD || insn.opcode() == IrOpcode.STACK_STORE) {
            return result;
        }
        var ir = ops.currentIr();
        var origins = StatementUtils.origins(ir, insn.sourceOffset());
        if (insn.opcode() == IrOpcode.NEW && ops.currentNewToInit().containsKey(insn.id())) {
            // 只关联通过接收者身份验证的初始化调用, 不按类名匹配嵌套 new.
            origins = new ArrayList<>(origins);
            for (var init : ops.currentNewToInit().get(insn.id())) {
                origins.addAll(StatementUtils.origins(ir, init.sourceOffset()));
            }
        }
        // 布尔条件可能直接返回共享的 PHI 操作数, 不将本次分支回写到其他引用.
        if (result.origins().isEmpty()) {
            result.setOrigins(origins);
        }
        return result;
    }

    // 构造当前运算, 递归操作数仍通过 translateExpr 独立记录.
    private Expression buildExpression(IrInstruction insn) {
        return switch (insn.opcode()) {

            // 常量
            case CONST -> ops.constToExpr(insn);

            // 变量加载
            case LOAD -> {
                if (!insn.operands().isEmpty() && insn.operands().getFirst() instanceof Variable v) {
                    yield ops.varToExpr(v);
                }
                yield new VarExpr("var");
            }

            // 变量存储 → 赋值
            case STORE -> {
                Value target = insn.operands().getFirst();
                Value source = insn.operands().size() > 1 ? insn.operands().get(1) : null;
                Expression lhs;
                if (target instanceof Variable v) {
                    lhs = ops.varToExpr(v);
                } else {
                    lhs = ops.valueToExpr(target);
                }
                Expression rhs = source != null ? ops.valueToExpr(source) : new VarExpr("varUnresolved");
                // 重新赋值给 boolean 变量:JVM 以 int 0/1 存储,
                // 三元分支的 0/1 字面量须转布尔(否则 boolean = cond ? 0 : 1 编译失败).
                if (target instanceof Variable tv) {
                    JavaType lt = tv.genericType() != null ? tv.genericType() : tv.type();
                    rhs = ExprCleanup.markTargetDiamond(rhs, lt);
                    if (lt != null && (lt.kind() == TypeKind.BOOLEAN
                                || lt.kind() == TypeKind.INT && ops.isVarInBooleanContext(tv))) {
                        rhs = booleanSource(rhs, source);
                    }
                }
                // 复合赋值检测:x = x OP y → x OP= y
                // 检测到时仅使用右操作数(剥离重复的左操作数)
                BinaryOperator compoundOp = ExprCleanup.detectCompoundOp(lhs, rhs);
                Expression assignRhs = rhs;
                if (compoundOp != null && rhs instanceof BinExpr bin) {
                    assignRhs = bin.right(); // 剥离重复的左操作数
                }
                // x += 1 → x++  /  x -= 1 → x--
                if (compoundOp != null && StatementUtils.isOneLiteral(assignRhs)) {
                    if (compoundOp == BinaryOperator.ADD) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_INC, lhs);
                    } else if (compoundOp == BinaryOperator.SUB) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_DEC, lhs);
                    }
                }
                // 自增/自减检测:x = x + 1 → x++, x = x - 1 → x--
                if (compoundOp == null && rhs instanceof BinExpr bin
                        && ExprCleanup.expressionsMatch(lhs, bin.left())) {
                    UnaryOperator incOp = StatementUtils.detectIncrement(bin);
                    if (incOp != null) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(incOp, lhs);
                    }
                }
                yield new AssignExpr(lhs, assignRhs, compoundOp);
            }

            // 字段加载——在隐式 'this' 上仅使用字段名,
            // 除非存在同名的局部变量造成歧义.
            // 对于带有 DECLARING_CLASS 标记的静态字段,输出 ClassName.fieldName.
            case FIELD_LOAD -> {
                Expression obj = insn.operands().isEmpty() ? null : ops.valueToExpr(insn.operands().getFirst());
                String fName = insn.nameHint() != null ? insn.nameHint() : "field";
                // 检查是否有声明类注解的静态字段
                if (insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.DECLARING_CLASS)) {
                    var dcAnn = insn.getAnnotation(
                            com.bingbaihanji.bdec.semantic.SemanticTag.DECLARING_CLASS);
                    if (dcAnn != null) {
                        String dc = dcAnn.getString(
                                com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_DECLARING_CLASS);
                        if (dc != null) {
                            int lastSlash = dc.lastIndexOf('/');
                            String simple = lastSlash >= 0
                                    ? dc.substring(lastSlash + 1) : dc;
                            // 内部类/内部枚举(如 EnumSwitchCheck$Color 的静态字段 RED):
                            // 源码中用其简单名引用(Color.RED),不能保留 $ 二进名.
                            int lastDollar = nestedSeparator(simple);
                            obj = new VarExpr(lastDollar >= 0 && lastDollar + 1 < simple.length()
                                    && Character.isJavaIdentifierStart(simple.charAt(lastDollar + 1))
                                    ? simple.substring(lastDollar + 1) : simple);
                        }
                    }
                }
                // 在实例方法中,对 'this' 的字段加载 → 仅使用字段名,
                // 除非局部变量与该字段名冲突(如 "lock = this.lock")
                if (ops.isInstanceMethod() && obj instanceof VarExpr v && "this".equals(v.name())) {
                    if (!ops.localVarShadowsField(fName)) {
                        yield new VarExpr(fName);
                    }
                }
                yield new FieldAccessExpr(obj, fName);
            }

            // 字段存储 → 字段赋值
            case FIELD_STORE -> {
                // 操作数布局:静态字段(PUTSTATIC)仅 [value],实例字段(PUTFIELD)为 [obj, value].
                // 值始终是最后一个操作数;对象仅实例字段存在.按布局取,避免静态字段被
                // 误当成 obj,值被解析为 null 而回退 varUnresolved.
                Value val = !insn.operands().isEmpty() ? insn.operands().getLast() : null;
                Value obj = insn.operands().size() > 1 ? insn.operands().getFirst() : null;
                String fName = insn.nameHint() != null ? insn.nameHint() : "field";
                // 始终使用 this.fieldName 进行实例字段存储,
                // 使输出能够清晰区分字段赋值和局部变量赋值.
                // 防止将 "this.capacity = x" 错误输出为 "capacity = x".
                Expression lhs;
                if (ops.isInstanceMethod() && obj instanceof Variable v && v.slot() == 0) {
                    lhs = new FieldAccessExpr(new VarExpr("this"), fName);
                } else if (obj instanceof Variable v) {
                    lhs = new FieldAccessExpr(ops.varToExpr(v), fName);
                } else if (obj != null) {
                    // 字段存储目标可以是任意表达式(如 pathPoints.get(0).x / state.endX),
                    // 不能因目标不是简单变量就丢弃对象表达式.
                    lhs = new FieldAccessExpr(ops.valueToExpr(obj), fName);
                } else {
                    lhs = new FieldAccessExpr(null, fName);
                }
                Expression rhs = val != null ? ops.valueToExpr(val) : new VarExpr("varUnresolved");
                if (insn.hasTag(SemanticTag.BOOLEAN_FIELD)) {
                    rhs = ExprCleanup.coerceBooleanLiterals(rhs);
                }
                // 字段存储同样应用复合赋值和自增/自减检测
                BinaryOperator compoundOp = ExprCleanup.detectCompoundOp(lhs, rhs);
                Expression assignRhs = rhs;
                if (compoundOp != null && rhs instanceof BinExpr bin) {
                    assignRhs = bin.right();
                }
                // += 1 → ++, -= 1 → --
                if (compoundOp != null && StatementUtils.isOneLiteral(assignRhs)) {
                    if (compoundOp == BinaryOperator.ADD) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_INC, lhs);
                    } else if (compoundOp == BinaryOperator.SUB) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_DEC, lhs);
                    }
                }
                if (compoundOp == null && rhs instanceof BinExpr bin
                        && ExprCleanup.expressionsMatch(lhs, bin.left())) {
                    UnaryOperator incOp = StatementUtils.detectIncrement(bin);
                    if (incOp != null) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(incOp, lhs);
                    }
                }
                yield new AssignExpr(lhs, assignRhs, compoundOp);
            }

            // 二元运算——使用原始字节码操作码推断运算符
            case BINARY -> {
                if (insn.operands().size() >= 2) {
                    Expression left = ops.valueToExpr(insn.operands().get(0));
                    Expression right = ops.valueToExpr(insn.operands().get(1));
                    BinaryOperator binOp = IrInstruction.binaryOpFromBytecode(insn.originalOpcode());
                    yield new BinExpr(binOp != null ? binOp : BinaryOperator.ADD, left, right);
                }
                yield new VarExpr("/* binary */");
            }

            // 比较运算
            case COMPARE -> {
                if (insn.operands().size() >= 2) {
                    Expression left = ops.valueToExpr(insn.operands().get(0));
                    Expression right = ops.valueToExpr(insn.operands().get(1));
                    yield new BinExpr(BinaryOperator.EQ, left, right);
                }
                yield new VarExpr("/* compare */");
            }

            // 条件——使用原始字节码操作码推断比较运算符
            case CONDITION -> {
                if (insn.operands().size() >= 2) {
                    Value leftOp = insn.operands().get(0);
                    Value rightOp = insn.operands().get(1);

                    // 检测布尔变量与 0 的比较:
                    //   boolean == 0 → !boolean,  boolean != 0 → boolean
                    // 此处理用于将 IFEQ/IFNE 字节码转为 if(flag) / if(!flag).
                    // 同时处理返回布尔的函数调用(desiredAssertionStatus 等).
                    // 短路合并(boolean r = a && b)的 r 在字节码中存为 int 0/1,
                    // 但其定义 STORE←PHI 已被折叠为布尔表达式——同样按布尔处理.
                    boolean leftIsBool = StatementUtils.isBooleanValue(leftOp)
                            || ops.isBooleanPhiReplacedVariable(leftOp);
                    boolean rightIsBool = StatementUtils.isBooleanValue(rightOp)
                            || ops.isBooleanPhiReplacedVariable(rightOp);
                    boolean rightIsZero = rightOp instanceof ConstantValue cv
                            && cv.value() instanceof Integer i && i == 0;
                    boolean leftIsZero = leftOp instanceof ConstantValue cv
                            && cv.value() instanceof Integer i && i == 0;

                    BinaryOperator cmpOp = IrInstruction.binaryOpFromBytecode(insn.originalOpcode());

                    // 布尔+0 简化:仅当布尔值不来自 COMPARE 时适用.
                    // COMPARE+CONDITION 需要保留原始比较运算符(如 GT),
                    // 由下方的 COMPARE 合并逻辑处理.
                    boolean leftFromCompare = leftOp instanceof InstructionRef ref
                            && ref.instruction().opcode() == IrOpcode.COMPARE;
                    boolean rightFromCompare = rightOp instanceof InstructionRef ref
                            && ref.instruction().opcode() == IrOpcode.COMPARE;

                    if (leftIsBool && rightIsZero && !leftFromCompare) {
                        Expression varExpr = ops.valueToExpr(leftOp);
                        if (cmpOp == BinaryOperator.EQ) {
                            yield new UnExpr(UnaryOperator.NOT, varExpr);
                        } else if (cmpOp == BinaryOperator.NE) {
                            yield varExpr;
                        }
                    }
                    if (rightIsBool && leftIsZero && !rightFromCompare) {
                        Expression varExpr = ops.valueToExpr(rightOp);
                        if (cmpOp == BinaryOperator.EQ) {
                            yield new UnExpr(UnaryOperator.NOT, varExpr);
                        } else if (cmpOp == BinaryOperator.NE) {
                            yield varExpr;
                        }
                    }

                    // 检测 COMPARE+CONDITION 模式
                    Value cmpVal = null;
                    if (rightOp instanceof InstructionRef ref
                            && ref.instruction().opcode() == IrOpcode.COMPARE) {
                        cmpVal = rightOp;
                    } else if (leftOp instanceof InstructionRef ref
                            && ref.instruction().opcode() == IrOpcode.COMPARE) {
                        cmpVal = leftOp;
                    }

                    if (cmpVal != null) {
                        IrInstruction cmp = ((InstructionRef) cmpVal).instruction();
                        if (cmp.operands().size() >= 2) {
                            Expression cmpLeft = ops.valueToExpr(cmp.operands().get(0));
                            Expression cmpRight = ops.valueToExpr(cmp.operands().get(1));
                            BinaryOperator cmpBinOp = IrInstruction.binaryOpFromBytecode(
                                    insn.originalOpcode());
                            if (cmpBinOp != null) {
                                yield new BinExpr(cmpBinOp, cmpLeft, cmpRight);
                            }
                        }
                    }

                    // 常规条件(无 COMPARE 合并)
                    Expression left = conditionOperand(insn, 0);
                    Expression right = conditionOperand(insn, 1);
                    if (cmpOp == BinaryOperator.EQ || cmpOp == BinaryOperator.NE) {
                        if (leftIsBool && right instanceof CondExpr) {
                            right = ExprCleanup.coerceBooleanLiterals(right);
                        } else if (rightIsBool && left instanceof CondExpr) {
                            left = ExprCleanup.coerceBooleanLiterals(left);
                        }
                    }
                    yield new BinExpr(cmpOp != null ? cmpOp : BinaryOperator.EQ, left, right);
                }
                yield new VarExpr("/* condition */");
            }

            // 一元运算
            case UNARY -> {
                if (!insn.operands().isEmpty()) {
                    UnaryOperator uop = StatementUtils.inferUnaryOp(insn.originalOpcode());
                    yield new UnExpr(uop, ops.valueToExpr(insn.operands().getFirst()));
                }
                yield new VarExpr("/* unary */");
            }

            // 方法调用——第一个操作数是接收者(非静态调用时)
            case INVOKE -> {
                // Invokedynamic(lambda / 方法引用):改为生成 LambdaExpr
                if (insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.INDY)) {
                    yield ops.indyTranslator().translate(insn);
                }

                List<Expression> args = new ArrayList<>();
                boolean isConstructor = insn.hasTag(
                        com.bingbaihanji.bdec.semantic.SemanticTag.CONSTRUCTOR_DELEGATION)
                        || insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.THIS_CONSTRUCTOR)
                        || insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_CONSTRUCTOR);

                String mName = insn.nameHint() != null ? insn.nameHint() : "method";

                // 第一个操作数是接收者(IrBuilder 将其存储为目标)
                int argStart = 0;
                Expression target = null;
                if (isConstructor) {
                    // 构造函数:第一个操作数是 'this' (ALOAD_0)——跳过,使用语义名称
                    argStart = 1;
                    if (insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_CONSTRUCTOR)) {
                        mName = "super";
                    } else if (insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.THIS_CONSTRUCTOR)) {
                        mName = "this";
                    } else {
                        // 对象创建:NEW + INVOKESPECIAL <init> 模式
                        // 将 "<init>" 替换为目标类的简单名称
                        var ann = insn.getAnnotation(
                                com.bingbaihanji.bdec.semantic.SemanticTag.CONSTRUCTOR_DELEGATION);
                        if (ann != null) {
                            String targetClass = ann.getString(
                                    com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_TARGET_CLASS);
                            if (targetClass != null) {
                                int lastSlash = targetClass.lastIndexOf('/');
                                String simple = lastSlash >= 0
                                        ? targetClass.substring(lastSlash + 1)
                                        : targetClass;
                                // 嵌套类字节码名 Outer$Inner → 源码简单名 Inner
                                //(AstBuilder 已为嵌套类型收集 import),避免保留 $ 二进名.
                                int lastDollar = nestedSeparator(simple);
                                mName = lastDollar >= 0
                                        ? simple.substring(lastDollar + 1) : simple;
                            }
                        }
                    }
                } else if (insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.DECLARING_CLASS)) {
                    // 带声明类注解的静态调用 → 使用类名作为目标
                    var dcAnn = insn.getAnnotation(
                            com.bingbaihanji.bdec.semantic.SemanticTag.DECLARING_CLASS);
                    if (dcAnn != null) {
                        String dc = dcAnn.getString(
                                com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_DECLARING_CLASS);
                        if (dc != null) {
                            // 静态调用目标:顶层类取包分隔后的简单名(com/foo/Bar → Bar);
                            // 嵌套类/嵌套枚举(com/foo/Outer$Inner 或默认包的
                            // Outer$Inner,如 EnumBinName$Color)取最后一个 $ 之后的段
                            // (→ Inner/Color).同一编译单元内嵌套类型以简单名可见,
                            // 与下方 FIELD_LOAD 的静态字段目标处理保持同一约定;
                            // 跨文件嵌套类(如 java/util/Map$Entry)理论上需
                            // Outer.Inner + import,此处先按同编译单元简单名处理.
                            // 匿名类($ 后跟数字)不适用此场景(源码无法对匿名类做静态调用).
                            int lastSlash = dc.lastIndexOf('/');
                            String simple = lastSlash >= 0
                                    ? dc.substring(lastSlash + 1) : dc;
                            int lastDollar = nestedSeparator(simple);
                            target = new VarExpr(lastDollar >= 0
                                    ? simple.substring(lastDollar + 1) : simple);
                        }
                    }
                    argStart = 0; // 所有操作数均为参数(无接收者)
                } else if (!insn.operands().isEmpty()) {
                    // 普通调用:第一个操作数是接收者 → 转为 target 表达式
                    Value firstOp = insn.operands().getFirst();
                    target = insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_METHOD)
                            ? new VarExpr("super") : ops.valueToExpr(firstOp);
                    argStart = 1;
                } else {
                    // 无注解的静态调用——无目标
                    argStart = 0;
                }

                // Number 上的 doubleValue()/intValue() 是真实数值转换(非装箱拆箱):
                // 加显式 (Number) 标记,避免 BoxingRewriter 误删拆箱调用.
                if (target != null && argStart > 0 && !insn.operands().isEmpty()
                        && isNumberUnboxMethod(mName)) {
                    Value receiver = insn.operands().getFirst();
                    JavaType rt = receiver.type();
                    if (rt != null && rt.kind() == TypeKind.CLASS
                            && "java/lang/Number".equals(rt.internalName())) {
                        target = new CastExpr(JavaType.classType("java/lang/Number"), target);
                    }
                }
                java.util.Set<Integer> boolArgIdx = new java.util.HashSet<>();
                var boolAnn = insn.getAnnotation(
                        com.bingbaihanji.bdec.semantic.SemanticTag.BOOLEAN_ARGS);
                if (boolAnn != null) {
                    String idxStr = boolAnn.getString(
                            com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_BOOLEAN_ARGS);
                    if (idxStr != null) {
                        for (String part : idxStr.split(",")) {
                            try {
                                boolArgIdx.add(Integer.parseInt(part.trim()));
                            } catch (NumberFormatException ignored) {
                                // 忽略
                            }
                        }
                    }
                }
                for (int i = argStart; i < insn.operands().size(); i++) {
                    Expression arg = ops.valueToExpr(insn.operands().get(i));
                    int paramIdx = i - argStart;
                    if (boolArgIdx.contains(paramIdx)) {
                        arg = booleanSource(arg, insn.operands().get(i));
                    } else if (insn.hasTag(SemanticTag.NUMERIC_ARGS)
                            && insn.getAnnotation(SemanticTag.NUMERIC_ARGS).get("types", null) instanceof JavaType[] types
                            && paramIdx < types.length) {
                        var expected = types[paramIdx];
                        if (JavaType.BOOLEAN.equals(insn.operands().get(i).type())) {
                            arg = numericBoolean(arg, expected);
                        } else if (arg instanceof CondExpr && (expected.kind() == TypeKind.BYTE
                                || expected.kind() == TypeKind.SHORT || expected.kind() == TypeKind.CHAR)) {
                            arg = new CastExpr(expected, arg);
                        }
                    }
                    // 泛型参数强转:自类方法泛型参数为类型变量而实参被擦除为
                    // Object 时插入 (K)/(V)(如 readObject 的 put(key, value)
                    // → put((K) key, (V) value),参照 vineflower).
                    // lambda/方法引用由目标类型推断,不能外加 CastExpr——
                    // 强转成原始函数接口会使形参退化为 Object.
                    List<JavaType> genParams = insn.genericParamTypes();
                    if (genParams != null && paramIdx < genParams.size()
                            && !(arg instanceof com.bingbaihanji.bdec.ast.expr.LambdaExpr)) {
                        arg = ExprCleanup.applyGenericDeclCast(arg,
                                insn.operands().get(i).type(), genParams.get(paramIdx));
                    }
                    var overload = insn.getAnnotation(SemanticTag.OBJECT_OVERLOAD_ARGS);
                    if (overload != null && overload.get("positions", null) instanceof java.util.Set<?> positions
                            && positions.contains(paramIdx) && !(arg instanceof com.bingbaihanji.bdec.ast.expr.LambdaExpr)) {
                        arg = new CastExpr(JavaType.classType("java/lang/Object"), arg);
                    }
                    args.add(arg);
                }
                yield new InvocationExpr(target, mName, args, insn.resultType());
            }

            // 类型转换
            case CAST -> {
                Expression operand = !insn.operands().isEmpty()
                        ? ops.valueToExpr(insn.operands().getFirst()) : new VarExpr("varUnresolved");
                yield new CastExpr(insn.resultType(), operand,
                        ops.renderOffsetTypeAnnotations(
                                com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry.TARGET_CAST,
                                insn.sourceOffset()));
            }

            // 对象创建——若已折叠则携带合并后的构造函数参数
            case NEW -> {
                NewExpr created;
                if (ops.currentNewToInit().containsKey(insn.id())) {
                    List<IrInstruction> inits = ops.currentNewToInit().get(insn.id());
                    List<Expression> ctorArgs = new ArrayList<>();
                    for (IrInstruction init : inits) {
                        // 构造器 boolean 形参:实参中的 int 0/1(如 cond ? 0 : 1)
                        // 需转布尔字面量(字节码擦除布尔为 int)。
                        java.util.Set<Integer> ctorBoolIdx = new java.util.HashSet<>();
                        var boolAnn = init.getAnnotation(
                                com.bingbaihanji.bdec.semantic.SemanticTag.BOOLEAN_ARGS);
                        if (boolAnn != null) {
                            String idxStr = boolAnn.getString(
                                    com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_BOOLEAN_ARGS);
                            if (idxStr != null) {
                                for (String part : idxStr.split(",")) {
                                    try {
                                        ctorBoolIdx.add(Integer.parseInt(part.trim()));
                                    } catch (NumberFormatException ignored) {
                                        // 忽略
                                    }
                                }
                            }
                        }
                        int ctorParamIdx = 0;
                        // 第一个操作数是接收者, 可能为 NEW 本身或其暂存变量.
                        for (int i = 1; i < init.operands().size(); i++) {
                            Value op = init.operands().get(i);
                            Expression arg = ops.valueToExpr(op);
                            if (ctorBoolIdx.contains(ctorParamIdx)) {
                                arg = ExprCleanup.coerceBooleanLiterals(arg);
                            }
                            ctorArgs.add(arg);
                            ctorParamIdx++;
                        }
                    }
                    // NewExpr 构造函数为 (type, dimensions, constructorArgs)
                    // 注意:不再调用 stripEnclosingThis,因为 AstBuilder 保留了 this$0
                    // 构造函数参数,调用处需传递 this 以保持一致性
                    created = new NewExpr(insn.resultType(), List.of(), ctorArgs,
                            List.of(), List.of(), ops.renderOffsetTypeAnnotations(
                            com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry.TARGET_NEW,
                            insn.sourceOffset()));
                } else {
                    // NewExpr 构造函数为 (type, dimensions, constructorArgs)
                    created = new NewExpr(insn.resultType(), List.of(), List.of(),
                            List.of(), List.of(), ops.renderOffsetTypeAnnotations(
                            com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry.TARGET_NEW,
                            insn.sourceOffset()));
                }
                // 菱形推断(有参):泛型类 + 存在参数个数匹配且涉及类型变量的构造器
                // → 发射 new ArrayList<>(args),让 javac 从实参重推断类型实参.
                // 无参 new 由声明目标类型置位(见 translateStmt 的 STORE 声明分支).
                if (!created.constructorArgs().isEmpty()
                        && created.instantiatedType() != null
                        && created.instantiatedType().internalName() != null
                        && com.bingbaihanji.bdec.ir.GenericMethodResolver.isGenericClass(
                        created.instantiatedType().internalName())
                        && com.bingbaihanji.bdec.ir.GenericMethodResolver.ctorParamsBindTypeVars(
                        created.instantiatedType().internalName(),
                        created.constructorArgs().size())) {
                    created = created.withDiamond();
                }
                yield created;
            }
            case NEW_ARRAY -> {
                // 从操作数中提取数组大小(由 NEWARRAY/ANEWARRAY 弹出栈的值)
                List<Expression> dims = new ArrayList<>();
                for (Value op : insn.operands()) {
                    dims.add(ops.valueToExpr(op));
                }
                if (dims.isEmpty()) {
                    dims.add(new VarExpr("varUnresolved"));
                }
                yield new NewExpr(insn.resultType(), dims, List.of(),
                        List.of(), List.of(), ops.renderOffsetTypeAnnotations(
                        com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry.TARGET_NEW,
                        ops.arrayExprStartOffset(insn)));
            }

            // instanceof:nameHint 携带目标类内部名
            case INSTANCE_OF -> {
                Expression obj = !insn.operands().isEmpty()
                        ? ops.valueToExpr(insn.operands().getFirst()) : new VarExpr("obj");
                JavaType checkedType = insn.nameHint() != null
                        ? JavaType.classType(insn.nameHint())
                        : JavaType.classType("java/lang/Object");
                yield new InstanceOfExpr(obj, checkedType,
                        ops.renderOffsetTypeAnnotations(
                                com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry.TARGET_INSTANCEOF,
                                insn.sourceOffset()));
            }

            // 数组元素加载:a[i]
            case ARRAY_LOAD -> {
                Expression arr = !insn.operands().isEmpty()
                        ? ops.valueToExpr(insn.operands().get(0)) : new VarExpr("arr");
                Expression idx = insn.operands().size() > 1
                        ? ops.valueToExpr(insn.operands().get(1)) : new VarExpr("i");
                if (insn.operands().size() > 1 && StatementUtils.isBooleanValue(insn.operands().get(1))) {
                    idx = numericBoolean(idx, JavaType.INT);
                }
                yield new ArrayAccessExpr(arr, idx);
            }
            // 数组元素存储:a[i] = v
            case ARRAY_STORE -> {
                Expression arr = !insn.operands().isEmpty()
                        ? ops.valueToExpr(insn.operands().get(0)) : new VarExpr("arr");
                // 若数组操作数是多次引用的 NEW_ARRAY,
                // 使用临时变量而非内联 new 表达式(语义正确性).
                if (!insn.operands().isEmpty()
                        && insn.operands().get(0) instanceof InstructionRef ref
                        && ops.currentMultiRefArrayVar().containsKey(ref.instruction().id())) {
                    arr = new VarExpr(ops.currentMultiRefArrayVar().get(ref.instruction().id()));
                }
                Expression idx = insn.operands().size() > 1
                        ? ops.valueToExpr(insn.operands().get(1)) : new VarExpr("i");
                Expression val = insn.operands().size() > 2
                        ? ops.valueToExpr(insn.operands().get(2)) : new VarExpr("varUnresolved");
                if (!insn.operands().isEmpty()) {
                    Value arrVal = insn.operands().get(0);
                    if (arrVal.type() != null && arrVal.type().kind() == TypeKind.ARRAY
                            && arrVal.type().element() != null
                            && arrVal.type().element().kind() == TypeKind.BOOLEAN) {
                        val = ExprCleanup.coerceBooleanLiterals(val);
                    }
                }
                Expression lhs = new ArrayAccessExpr(arr, idx);
                // 数组元素复合赋值/自增检测:a[i] = a[i] + y → a[i] += y,
                // 数值 1 的加减转 a[i]++/a[i]--.需 ArrayAccess 结构相等匹配.
                BinaryOperator compoundOp = ExprCleanup.detectCompoundOp(lhs, val);
                Expression assignRhs = val;
                if (compoundOp != null && val instanceof BinExpr bin) {
                    assignRhs = bin.right();
                }
                if (compoundOp != null && StatementUtils.isOneLiteral(assignRhs)) {
                    if (compoundOp == BinaryOperator.ADD) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_INC, lhs);
                    } else if (compoundOp == BinaryOperator.SUB) {
                        yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_DEC, lhs);
                    }
                }
                yield new AssignExpr(lhs, assignRhs, compoundOp);
            }

            // 数组长度
            case ARRAY_LENGTH -> {
                Expression arr = !insn.operands().isEmpty()
                        ? ops.valueToExpr(insn.operands().getFirst()) : new VarExpr("arr");
                yield new FieldAccessExpr(arr, "length");
            }

            // 自增指令(IINC)——操作数: [readVar, writeVar, ConstantValue(incr)]
            case INC -> {
                if (insn.operands().size() >= 3 && insn.operands().getFirst() instanceof Variable v) {
                    Value incr = insn.operands().get(2); // 索引 2 是增量值
                    VarExpr var = ops.varToExpr(v);
                    Expression rhs = ops.valueToExpr(incr);
                    // x += c → 若 c == 1 则转为 x++,c == -1 转为 x--
                    if (rhs instanceof com.bingbaihanji.bdec.ast.expr.LitExpr lr
                            && lr.value() instanceof Integer i) {
                        if (i == 1) {
                            yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                    com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_INC, var);
                        }
                        if (i == -1) {
                            yield new com.bingbaihanji.bdec.ast.expr.UnExpr(
                                    com.bingbaihanji.bdec.ast.expr.UnaryOperator.POST_DEC, var);
                        }
                    }
                    yield new AssignExpr(var, new BinExpr(BinaryOperator.ADD, var, rhs));
                }
                yield new VarExpr("/* inc */");
            }

            // 抛出异常
            case THROW -> !insn.operands().isEmpty() ? ops.valueToExpr(insn.operands().getFirst()) : new VarExpr("ex");

            // PHI——选取属于当前分支上下文的操作数.
            // 如果已知当前正在翻译哪些块(branchBlocks 提示),
            // 选取定义指令位于这些块中的 PHI 操作数.
            // 否则选取第一个非平凡操作数.
            case PHI -> {
                // 条件赋值折叠已把此 PHI 折叠为三元表达式(见 IfTranslator)——
                // 后续 STORE 翻译时直接返回折叠结果,避免丢 false 分支值.
                Expression replaced = ops.phiReplacements().get(insn.id());
                if (replaced != null) {
                    yield replaced;
                }
                Expression resolved = null;
                if (ops.currentBranchBlocks() != null && ops.currentIr() != null) {
                    // 按前驱顺序匹配分支上下文:多来源 PHI(如类型 switch 的
                    // 多个 case 汇入同一 PHI)按当前 case 块所属前驱选取对应操作数.
                    var graph = ops.currentIr().controlFlowGraph();
                    com.bingbaihanji.bdec.cfg.BasicBlock phiBlock = null;
                    for (var b : graph.blocks()) {
                        if (b.id() == insn.blockId()) {
                            phiBlock = b;
                            break;
                        }
                    }
                    if (phiBlock != null) {
                        var preds = graph.predecessorsOf(phiBlock);
                        int matchIdx = -1;
                        int matches = 0;
                        for (int i = 0; i < preds.size() && i < insn.operands().size(); i++) {
                            if (ops.currentBranchBlocks().contains(preds.get(i).id())) {
                                matchIdx = i;
                                matches++;
                            }
                        }
                        // 仅当当前上下文精确命中唯一前驱时按前驱取操作数;
                        // 多个前驱都命中(整个分支区域)时交给三元重建逻辑.
                        if (matches == 1) {
                            resolved = ops.valueToExpr(insn.operands().get(matchIdx));
                        }
                    }
                }
                if (resolved == null && ops.currentBranchBlocks() != null) {
                    // 按"操作数来源块数"区分:
                    // 单来源(全同一块或全常量/变量)→ 分支选择(如循环/if 汇合点
                    // 的 PHI 从当前分支取值);多来源(不同块的 InstructionRef 或
                    // 常量/变量混合)→ 嵌套三元(如 toString 的
                    // builder.append(cond ? A : B)——外层 if 的 else 分支上下文
                    // [2-13] 覆盖了三元的两条分支),取单个操作数会丢另一分支值,
                    // 须走 resolvePhiAsTernary 还原.
                    java.util.Set<Integer> sourceBlocks = new java.util.HashSet<>();
                    for (Value op : insn.operands()) {
                        if (op instanceof InstructionRef ref) {
                            sourceBlocks.add(ref.instruction().blockId());
                        } else {
                            sourceBlocks.add(-1);
                        }
                    }
                    if (sourceBlocks.size() == 1) {
                        for (Value op : insn.operands()) {
                            if (op instanceof InstructionRef ref
                                    && ops.currentBranchBlocks().contains(ref.instruction().blockId())) {
                                resolved = translateExpr(ref.instruction());
                                break;
                            }
                        }
                    }
                }
                if (resolved == null) {
                    // value 位置的三元重建:PHI 作为 CONDITION/BINARY 等指令的
                    // 操作数被消费时,按 CFG 菱形还原为 CondExpr,避免取首操作数
                    // 静默丢 false 分支值.
                    if (ops.currentIr() != null) {
                        resolved = IfTranslator.resolvePhiAsTernary(ops, insn, ops.currentIr());
                    }
                }
                if (resolved == null) {
                    for (Value op : insn.operands()) {
                        if (op instanceof InstructionRef ref) {
                            resolved = translateExpr(ref.instruction());
                            break;
                        }
                        if (op instanceof ConstantValue(Object value, JavaType type)) {
                            resolved = new LitExpr(value, type);
                            break;
                        }
                        if (op instanceof com.bingbaihanji.bdec.ir.DynamicConstantValue dcv) {
                            resolved = ExpressionTranslator.dynamicConstToExpr(dcv);
                            break;
                        }
                        if (op instanceof Variable v) {
                            resolved = ops.varToExpr(v);
                            break;
                        }
                    }
                }
                yield resolved != null ? resolved : new VarExpr("merge" + insn.id());
            }

            default -> new VarExpr("/* " + insn.opcode() + " */");
        };
    }

}

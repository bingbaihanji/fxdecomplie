package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.bytecode.model.ClassFileModel;
import com.bingbaihanji.bdec.bytecode.model.Instruction;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.FieldDeclaration;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.bytecode.model.constantpool.ConstantPoolEntry;
import com.bingbaihanji.bdec.bytecode.parser.ClassFileReader;
import com.bingbaihanji.bdec.bytecode.parser.ConstantPoolParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 枚举 Switch 重写器,检测 javac 生成的枚举 switch 辅助代码,
 * 将其缩减还原为原生的 {@code switch (enumValue)} 语句.
 *
 * <p>当 javac 编译 {@code switch(enumValue)} 时,会生成一个合成的内部类,
 * 其中包含一个 {@code $SwitchMap$} int 数组,将枚举序数映射为小整数(1, 2, 3...).
 * 实际的 switch 语句会使用该数组:
 * <pre>
 *   switch ($SwitchMap$EnumClass[enumValue.ordinal()]) {
 *       case 1: ... break;
 *       case 2: ... break;
 *   }
 * </pre>
 *
 * <p>本重写器检测 switch 判别式中的 {@code $SwitchMap$} 模式,
 * 将数组加序数表达式替换为原始的枚举变量,并移除编译单元中的合成 SwitchMap 类.
 *
 * <p>设计参考 CFR 的 {@code SwitchReWriter.rewriteEnumSwitch()}
 * 和 Vineflower 的 {@code SwitchMapProcessor}.
 */
public class EnumSwitchRewriter implements RewriteRule {

    /** 判断字段名是否指示 SwitchMap int 数组 */
    private static boolean isSwitchMapFieldName(String name) {
        return name.startsWith("$SwitchMap$") || name.contains("SwitchMap");
    }

    /** 从可能是 {@link FieldAccessExpr} 的表达式中提取字段名 */
    private static String extractFieldName(Expression expr) {
        if (expr instanceof FieldAccessExpr fae) {
            return fae.fieldName();
        }
        return null;
    }

    // ======== 阶段一:收集 SwitchMap 信息 ========

    @Override
    public String name() {return "enum-switch";}

    @Override
    public RewriteRuleKind kind() {return RewriteRuleKind.ENUM_SWITCH;}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        // 阶段一:从所有嵌套层级的类型中收集 $SwitchMap$ 字段名
        Set<String> switchMapFieldNames = new HashSet<>();
        collectSwitchMapFieldNames(unit.types(), switchMapFieldNames);

        // 阶段二:重写每个类型——查找并重写枚举 switch 判别式,移除合成 SwitchMap 类型
        List<TypeDeclaration> newTypes = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            TypeDeclaration rewritten = rewriteType(td, switchMapFieldNames, context);
            if (rewritten != null) {
                newTypes.add(rewritten);
            }
        }

        return new CompilationUnit(unit.packageName(), unit.imports(), newTypes, unit.innerClassNames());
    }

    /** 递归收集所有类型中类似 SwitchMap 数组的字段名 */
    private void collectSwitchMapFieldNames(List<TypeDeclaration> types, Set<String> names) {
        for (TypeDeclaration td : types) {
            collectFromType(td, names);
        }
    }

    /** 从单个类型声明中收集 SwitchMap 字段名 */
    private void collectFromType(TypeDeclaration td, Set<String> names) {
        for (AstNode member : td.children()) {
            if (member instanceof FieldDeclaration fd) {
                String name = fd.name();
                if (name != null && isSwitchMapFieldName(name)) {
                    names.add(name);
                }
            } else if (member instanceof TypeDeclaration nested) {
                collectFromType(nested, names);
            }
        }
    }

    // ======== 阶段二:重写类型声明 ========

    /**
     * 重写类型声明:
     * <ul>
     *   <li>若该类型本身是 SwitchMap 持有者,返回 {@code null} 将其移除.</li>
     *   <li>否则递归重写方法(转换枚举 switch)和嵌套类型.</li>
     * </ul>
     */
    private TypeDeclaration rewriteType(TypeDeclaration td, Set<String> switchMapFieldNames, DecompileContext context) {
        if (isSwitchMapType(td, switchMapFieldNames)) {
            return null; // 移除合成 SwitchMap 类型
        }

        List<AstNode> newMembers = new ArrayList<>();
        for (AstNode member : td.children()) {
            if (member instanceof TypeDeclaration nested) {
                TypeDeclaration rewritten = rewriteType(nested, switchMapFieldNames, context);
                if (rewritten != null) {
                    newMembers.add(rewritten);
                }
            } else if (member instanceof MethodDeclaration md) {
                newMembers.add(rewriteMethod(md, switchMapFieldNames, context));
            } else {
                newMembers.add(member);
            }
        }

        return withMembers(td, newMembers);
    }

    /**
     * 判断类型是否为应移除的合成 SwitchMap 持有者.
     * 检查类型名是否匹配 SwitchMap 模式,以及是否包含 {@code $SwitchMap$} 静态字段.
     */
    private boolean isSwitchMapType(TypeDeclaration td, Set<String> switchMapFieldNames) {
        String name = td.simpleName();
        if (name != null && (name.startsWith("$SwitchMap$") || name.contains("SwitchMap"))) {
            return true;
        }
        // 匿名内部类持有者:检查该类型的字段是否包含已识别的 $SwitchMap$ 字段
        for (AstNode member : td.children()) {
            if (member instanceof FieldDeclaration fd) {
                String fieldName = fd.name();
                if (fieldName != null && switchMapFieldNames.contains(fieldName)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 重写方法声明中的方法体 */
    private MethodDeclaration rewriteMethod(MethodDeclaration md, Set<String> switchMapFieldNames, DecompileContext context) {
        Statement newBody = md.body() != null ? rewriteStatement(md.body(), switchMapFieldNames, context) : null;
        return withBody(md, newBody);
    }

    /** 递归重写各种语句类型 */
    private Statement rewriteStatement(Statement s, Set<String> switchMapFieldNames, DecompileContext context) {
        if (s instanceof BlockStatement bs) {
            List<Statement> newStmts = new ArrayList<>();
            for (Statement st : bs.statements()) {
                if (st instanceof VariableDeclaration vd && expandMappedValue(vd, context, newStmts)) {
                    continue;
                }
                newStmts.add(rewriteStatement(st, switchMapFieldNames, context));
            }
            return new BlockStatement(newStmts);
        }
        if (s instanceof IfStatement i) {
            return i.derived(new IfStatement(i.condition(),
                    rewriteStatement(i.thenBranch(), switchMapFieldNames, context),
                    i.elseBranch() != null
                            ? rewriteStatement(i.elseBranch(), switchMapFieldNames, context) : null));
        }
        if (s instanceof LoopStatement l) {
            return withLoopBody(l, rewriteStatement(l.body(), switchMapFieldNames, context));
        }
        if (s instanceof TryStatement t) {
            List<TryStatement.CatchClause> newCatches = new ArrayList<>();
            for (TryStatement.CatchClause cc : t.catchClauses()) {
                newCatches.add(cc.withBody(rewriteStatement(cc.body(), switchMapFieldNames, context)));
            }
            return t.rebuild(
                    rewriteStatement(t.tryBody(), switchMapFieldNames, context),
                    newCatches,
                    t.finallyBody() != null
                            ? rewriteStatement(t.finallyBody(), switchMapFieldNames, context) : null,
                    t.resources());
        }
        if (s instanceof SynchronizedStatement sync) {
            return sync.derived(new SynchronizedStatement(sync.monitorObject(),
                    rewriteStatement(sync.body(), switchMapFieldNames, context)));
        }
        if (s instanceof SwitchStatement sw) {
            return rewriteSwitch(sw, switchMapFieldNames, context);
        }
        return s;
    }

    // D8 可将 switch 降为对临时整数的多次比较. 只读取实际持有类的单一映射表,
    // 不假定整数等于 ordinal + 1, 也不重复求值枚举表达式.
    private boolean expandMappedValue(VariableDeclaration vd, DecompileContext context, List<Statement> result) {
        if (!(vd.initializer() instanceof ArrayAccessExpr array) || !(array.array() instanceof FieldAccessExpr field)
                || !(field.target() instanceof VarExpr owner) || !isSwitchMapFieldName(field.fieldName())
                || context == null || context.classFile() == null || !JavaType.INT.equals(vd.type())) {
            return false;
        }
        Expression selector = tryRewriteDiscriminant(array, Set.of());
        String outer = context.classFile().internalName();
        String holder = outer.substring(0, outer.lastIndexOf('/') + 1) + owner.name();
        if (selector == array || !holder.startsWith(outer + "$") || !owner.name().matches(".*\\$[0-9]+")) {
            return false;
        }
        byte[] bytes = context.loadClassBytes(holder);
        if (bytes == null) {
            return false;
        }
        var labels = new java.util.LinkedHashMap<Integer, String>();
        try {
            var model = new ClassFileReader().read(holder, bytes);
            if (model.fields().size() != 1 || !field.fieldName().equals(model.fields().getFirst().name())
                    || model.methods().size() != 1 || !"<clinit>".equals(model.methods().getFirst().name())) {
                return false;
            }
            parseSwitchMapClinit(model, resolveEnumInternalName(field.fieldName(), context), field.fieldName(), labels);
            long writes = model.methods().getFirst().instructions().stream().filter(i -> i.opcode() == 0x4f).count();
            if (labels.isEmpty() || labels.size() != writes || new HashSet<>(labels.values()).size() != writes) {
                return false;
            }
        } catch (Exception invalidHolder) {
            return false;
        }
        var cases = new ArrayList<SwitchStatement.CaseGroup>();
        labels.forEach((key, name) -> {
            var assign = new AssignExpr(new VarExpr(vd.name()), new LitExpr(key, JavaType.INT));
            cases.add(new SwitchStatement.CaseGroup(List.of(new VarExpr(name)),
                    List.of(new ExpressionStatement(assign), new BreakStatement()), false));
        });
        result.add(new VariableDeclaration(vd.type(), vd.name(), new LitExpr(0, JavaType.INT), vd.typeAnnotations()));
        result.add(vd.derived(new SwitchStatement(selector, cases)));
        return true;
    }

    /**
     * 检查 switch 判别式是否使用了 SwitchMap 模式,若是则重写;
     * 同时递归处理各 case 分支体.
     */
    private SwitchStatement rewriteSwitch(SwitchStatement sw, Set<String> switchMapFieldNames,
                                          DecompileContext context) {
        // 尝试检测并重写枚举 switch 判别式
        Expression newDiscriminant = tryRewriteDiscriminant(sw.discriminant(), switchMapFieldNames);
        Map<Integer, String> labelMap = newDiscriminant != sw.discriminant()
                ? buildLabelMap(sw.discriminant(), context) : Map.of();

        // 递归处理 case 分支体
        List<SwitchStatement.CaseGroup> newCases = new ArrayList<>();
        for (SwitchStatement.CaseGroup cg : sw.cases()) {
            List<Statement> newBody = new ArrayList<>();
            for (Statement cs : cg.body()) {
                newBody.add(rewriteStatement(cs, switchMapFieldNames, context));
            }
            List<Expression> newLabels = new ArrayList<>();
            for (Expression label : cg.labels()) {
                if (label instanceof LitExpr lit && lit.value() instanceof Integer key
                        && labelMap.containsKey(key)) {
                    newLabels.add(new VarExpr(labelMap.get(key)));
                } else {
                    newLabels.add(label);
                }
            }
            newCases.add(new SwitchStatement.CaseGroup(newLabels, newBody, cg.isDefault()));
        }

        return sw.derived(new SwitchStatement(newDiscriminant, newCases, sw.isExpression()));
    }

    /** 从 SwitchMap 持有类的 &lt;clinit&gt; 解析 整数键 → 枚举常量名 映射. */
    private Map<Integer, String> buildLabelMap(Expression originalDiscriminant,
                                               DecompileContext context) {
        Map<Integer, String> map = new java.util.LinkedHashMap<>();
        if (!(originalDiscriminant instanceof ArrayAccessExpr aa)) {
            return map;
        }
        String fieldName = extractFieldName(aa.array());
        if (fieldName == null || !isSwitchMapFieldName(fieldName) || context == null
                || context.classFile() == null) {
            return map;
        }
        String enumInternal = resolveEnumInternalName(fieldName, context);
        String outer = context.classFile().internalName();
        // 优先从持有 SwitchMap 字段的合成内部类 <clinit> 解析精确映射
        for (var ice : context.classFile().innerClasses()) {
            String inner = ice.innerClass();
            if (inner == null || !inner.startsWith(outer + "$")) {
                continue;
            }
            byte[] bytes = context.loadClassBytes(inner);
            if (bytes == null) {
                continue;
            }
            try {
                ClassFileModel cf = new ClassFileReader().read(inner, bytes);
                boolean hasField = cf.fields().stream().anyMatch(f -> fieldName.equals(f.name()));
                if (!hasField) {
                    continue;
                }
                if (enumInternal != null) {
                    parseSwitchMapClinit(cf, enumInternal, fieldName, map);
                }
                if (!map.isEmpty()) {
                    return map;
                }
                // 外部枚举(如 javafx.scene.input.KeyCode)无法通过加载器取得字节码,
                // 直接从持有类 <clinit> 的 getstatic 字段引用解析枚举常量名.
                parseSwitchMapClinitByOwner(cf, fieldName, map);
                if (!map.isEmpty()) {
                    return map;
                }
            } catch (Exception ignored) {
                // 继续尝试其他内部类
            }
        }
        // 兜底:枚举常量声明顺序映射 1..N
        byte[] enumBytes = context.loadClassBytes(enumInternal);
        if (enumBytes != null) {
            try {
                ClassFileModel ecf = new ClassFileReader().read(enumInternal, enumBytes);
                int idx = 1;
                for (var f : ecf.fields()) {
                    if ((f.accessFlags() & com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ENUM) != 0) {
                        map.put(idx++, f.name());
                    }
                }
            } catch (Exception ignored) {
                // 忽略
            }
        }
        return map;
    }

    /** 由 $SwitchMap$&lt;内部名&gt; 字段名解析枚举类内部名. */
    private String resolveEnumInternalName(String fieldName, DecompileContext context) {
        String raw = fieldName.substring("$SwitchMap$".length());
        String[] parts = raw.split("\\$");
        for (int k = parts.length; k >= 1; k--) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) {
                    sb.append(i < k ? '/' : '$');
                }
                sb.append(parts[i]);
            }
            String cand = sb.toString();
            if (context.loadClassBytes(cand) != null) {
                return cand;
            }
        }
        return null;
    }

    /** 解析 SwitchMap 持有类 <clinit>:不依赖目标枚举可加载,直接按 getstatic
     *  的非持有类静态字段引用收集 键 → 枚举常量名 映射. */
    private void parseSwitchMapClinitByOwner(ClassFileModel cf, String switchMapField,
                                             Map<Integer, String> map) {
        MethodModel clinit = null;
        for (MethodModel m : cf.methods()) {
            if ("<clinit>".equals(m.name())) {
                clinit = m;
                break;
            }
        }
        if (clinit == null || clinit.instructions() == null) {
            return;
        }
        ConstantPoolEntry[] pool = cf.constantPool();
        String lastEnumConst = null;
        Integer pendingInt = null;
        for (Instruction insn : clinit.instructions()) {
            int op = insn.opcode();
            if (op == 0xb2 && !insn.rawOperands().isEmpty()) { // getstatic
                int idx = insn.rawOperands().get(0);
                if (idx > 0 && idx < pool.length && pool[idx] instanceof ConstantPoolEntry.CpFieldRef fr) {
                    String cls = ConstantPoolParser.className(pool, fr.classIndex());
                    if (!cf.internalName().equals(cls)) {
                        if (pool[fr.nameAndTypeIndex()] instanceof ConstantPoolEntry.CpNameAndType nt) {
                            String name = ConstantPoolParser.utf8(pool, nt.nameIndex());
                            if (!switchMapField.equals(name)) {
                                lastEnumConst = name;
                            }
                        }
                    }
                }
            } else if (op >= 2 && op <= 8) {
                pendingInt = op - 3;
            } else if (op == 16 && !insn.rawOperands().isEmpty()) {
                pendingInt = (int) (byte) insn.rawOperands().get(0).intValue();
            } else if (op == 17 && !insn.rawOperands().isEmpty()) {
                pendingInt = (int) (short) insn.rawOperands().get(0).intValue();
            } else if (op == 0x4f) { // iastore
                if (pendingInt != null && lastEnumConst != null) {
                    map.put(pendingInt, lastEnumConst);
                }
                pendingInt = null;
                lastEnumConst = null;
            }
        }
    }

    /** 解析 SwitchMap 类 <clinit>:getstatic Enum.CONST ... iconst_N/bipush ... iastore. */
    private void parseSwitchMapClinit(ClassFileModel cf, String enumInternal,
                                      String switchMapField, Map<Integer, String> map) {
        MethodModel clinit = null;
        for (MethodModel m : cf.methods()) {
            if ("<clinit>".equals(m.name())) {
                clinit = m;
                break;
            }
        }
        if (clinit == null || clinit.instructions() == null) {
            return;
        }
        ConstantPoolEntry[] pool = cf.constantPool();
        String lastEnumConst = null;
        Integer pendingInt = null;
        for (Instruction insn : clinit.instructions()) {
            int op = insn.opcode();
            if (op == 0xb2 && !insn.rawOperands().isEmpty()) { // getstatic
                int idx = insn.rawOperands().get(0);
                if (idx > 0 && idx < pool.length && pool[idx] instanceof ConstantPoolEntry.CpFieldRef fr) {
                    String cls = ConstantPoolParser.className(pool, fr.classIndex());
                    if (enumInternal != null && enumInternal.equals(cls)) {
                        if (pool[fr.nameAndTypeIndex()] instanceof ConstantPoolEntry.CpNameAndType nt) {
                            String name = ConstantPoolParser.utf8(pool, nt.nameIndex());
                            if (!switchMapField.equals(name)) {
                                lastEnumConst = name;
                            }
                        }
                    }
                }
            } else if (op >= 2 && op <= 8) { // iconst_m1..iconst_5
                pendingInt = op - 3;
            } else if (op == 16 && !insn.rawOperands().isEmpty()) { // bipush
                pendingInt = (int) (byte) insn.rawOperands().get(0).intValue();
            } else if (op == 17 && !insn.rawOperands().isEmpty()) { // sipush
                pendingInt = (int) (short) insn.rawOperands().get(0).intValue();
            } else if (op == 0x4f) { // iastore
                if (pendingInt != null && lastEnumConst != null) {
                    map.put(pendingInt, lastEnumConst);
                }
                pendingInt = null;
                lastEnumConst = null;
            }
        }
    }

    /**
     * 尝试匹配枚举 switch 模式并提取枚举变量.
     * 模式:{@code $SwitchMap$XXX[enumValue.ordinal()]}.
     *
     * <p>在 AST 中表示为:
     * <pre>
     *   ArrayAccessExpr(
     *       FieldAccessExpr(target, "$SwitchMap$..."),  // int 数组
     *       InvocationExpr(enumVar, "ordinal", [])       // enumVar.ordinal()
     *   )
     * </pre>
     *
     * @param discriminant 原始 switch 判别式
     * @param switchMapFieldNames 已收集的 SwitchMap 字段名集合
     * @return 若匹配成功则返回枚举变量表达式,否则返回原始表达式
     */
    private Expression tryRewriteDiscriminant(Expression discriminant,
                                              Set<String> switchMapFieldNames) {
        if (!(discriminant instanceof ArrayAccessExpr arrayAccess)) {
            return discriminant;
        }

        Expression arrayExpr = arrayAccess.array();
        Expression indexExpr = arrayAccess.index();

        // 被访问的数组必须引用 $SwitchMap$ 字段
        String fieldName = extractFieldName(arrayExpr);
        if (fieldName == null || !isSwitchMapFieldName(fieldName)) {
            return discriminant;
        }

        // 数组索引必须是 ordinal() 调用且无参数
        if (!(indexExpr instanceof InvocationExpr inv)) {
            return discriminant;
        }
        if (!"ordinal".equals(inv.methodName())) {
            return discriminant;
        }
        if (!inv.arguments().isEmpty()) {
            return discriminant;
        }

        // 从 ordinal() 的调用目标中提取枚举变量
        Expression enumTarget = inv.target();
        if (enumTarget == null) {
            return discriminant;
        }

        return enumTarget;
    }
}

package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 单个循环方法的源码和指令定位. 正文行号在前置声明全部确定后统一平移. */
final class DexLoopOutput {
    // 正文和完整方法分别核对同一字符上限.
    private static final int MAX_SOURCE_LENGTH = 65536;
    // 直线段自带一层方法缩进.
    private static final String INDENT = "    ";

    // 已包含方法起始行的签名.
    private final String header;
    // 方法参数和静态调用的包名不能被生成的名字遮蔽.
    private final Set<String> reserved;
    // 标签, PHI 和临时变量按发射顺序共用编号.
    private int suffix;
    // 按首次赋值顺序前置的 PHI 声明.
    private final List<String> declarations = new ArrayList<>();
    // 不含方法头和前置声明的正文.
    private final StringBuilder body = new StringBuilder();
    // 每条指令唯一对应的源码行.
    private final Map<Integer, Integer> lines = new HashMap<>();
    // 仅能定位到结构而非精确语句的指令.
    private final Set<Integer> structural = new HashSet<>();
    // 方法头占第一行, 下一行从第二行开始.
    private int row = 2;
    private int bodyStart = 2;
    // 方法体本身占一层.
    private int depth = 1;

    // 绑定当前方法的签名和保留名.
    DexLoopOutput(String header, Set<String> reserved) {
        this.header = header;
        this.reserved = reserved;
    }

    // 构造器前缀保留原有行号, 正文声明插入在委托之后.
    void prelude(DexFrontend.Preview part) {
        require(lines.isEmpty() && header.equals(part.source()));
        lines.putAll(part.lines());
        structural.addAll(part.structural());
        row = (int) header.lines().count() + 1;
        bodyStart = row;
    }

    // 避开方法参数及静态调用的包名.
    String freshName() {
        return freshName("loopState");
    }

    // 前向块标签不暗示存在回边.
    String freshName(String prefix) {
        String name;
        do {
            name = prefix + suffix++;
        } while (reserved.contains(name));
        return name;
    }

    // 声明只占方法开头的行, 不推进正文行号.
    String declare(String javaType) {
        String name = freshName();
        declarations.add(INDENT + javaType + " " + name + ";\n");
        return name;
    }

    // 共享异常尾部只消费尚未定位的指令.
    boolean hasLocation(int pc) {
        return lines.containsKey(pc);
    }

    // 不重复消费节点, 结构位置与精确位置分开记录.
    void mark(int pc, boolean inferred) {
        require(lines.put(pc, row) == null);
        if (inferred) {
            structural.add(pc);
        }
    }

    // 合并直线段的相对行号和缩进, move 可以只占结构位置.
    void append(DexFrontend.Preview part) {
        part.lines().forEach((pc, relative) -> require(lines.put(pc, row + relative - 1) == null));
        structural.addAll(part.structural());
        appendSource(part.source());
    }

    // 复制共享返回时只追加文本, 唯一行号留给原指令.
    void appendSharedReturn(int pc, DexFrontend.Preview part) {
        appendSource(part.source());
        structural.add(pc);
    }

    // 用当前词法层级替换直线段的方法缩进.
    private void appendSource(String source) {
        source.lines().forEach(text -> line(text.substring(INDENT.length())));
    }

    // 供区间校验读取当前词法深度.
    int depth() {
        return depth;
    }

    // 开启一个词法作用域.
    void open(String source) {
        line(source);
        depth++;
    }

    // 在同一行结束上一臂并开启同级的 else 或 catch.
    void nextArm(String clause) {
        depth--;
        open("} " + clause + " {");
    }

    // 结束当前词法作用域.
    void close() {
        depth--;
        line("}");
    }

    // 每写一行即检查正文预算.
    void line(String source) {
        body.append(INDENT.repeat(depth)).append(source).append('\n');
        require(body.length() <= MAX_SOURCE_LENGTH);
        row++;
    }

    // 校验指令覆盖和作用域, 将尾部结构位置限制在正文末行后再平移.
    DexFrontend.Preview finish(Set<Integer> instructions, List<DexFrontend.Protection> protections) {
        require(lines.keySet().equals(instructions) && depth == 1);
        lines.replaceAll((pc, line) -> line < bodyStart ? line : Math.min(line, row - 1) + declarations.size());
        String source = header + String.join("", declarations) + body + "}\n";
        require(source.length() <= MAX_SOURCE_LENGTH);
        return new DexFrontend.Preview(source, lines, structural, protections);
    }
}

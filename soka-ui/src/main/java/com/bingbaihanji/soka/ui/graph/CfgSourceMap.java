package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.service.navigation.JavaFlowSource;
import com.bingbaihanji.soka.service.navigation.JavaFlowSource.Kind;
import com.bingbaihanji.soka.ui.graph.CfgAnalyzer.Range;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 方法内的双向定位表. 优先使用引擎提供的 DEX 地址, 其次使用明确标注的结构推断. */
public final class CfgSourceMap {
    /** 合成锚点用于没有独立 Java 语句的隐式出口和跳板, 不作为指令来源. */
    public enum Origin { EXACT, STRUCTURE, SYNTHETIC }

    /** 零基显示行及其来源. 保留旧构造器和 exact 查询. */
    public record Line(int row, Origin origin) {
        public Line(int row, boolean exact) {
            this(row, exact ? Origin.EXACT : Origin.STRUCTURE);
        }

        public boolean exact() {
            return origin == Origin.EXACT;
        }
    }

    private final String descriptor;

    // 一个 Java 行可以覆盖多个基本块, 一个基本块也可包含多个语句.
    private final Map<Range, Map<Integer, Line>> rows = new LinkedHashMap<>();
    private final Range[] blocks;
    // 声明行用于反查入口, 仅在空构造器中作为首选定位.
    private int declaration = -1;

    /** 将块范围展开为指令索引, 反向点击不需要再次访问 DEX. */
    public CfgSourceMap(CfgAnalyzer.Graph graph) {
        descriptor = graph.descriptor();
        blocks = new Range[graph.instructions().size()];
        graph.blocks().values().stream().sorted(Comparator.comparingInt(Range::start)).forEach(block -> {
            rows.put(block, new LinkedHashMap<>());
            java.util.Arrays.fill(blocks, block.start(), block.end(), block);
        });
    }

    /** 构造期调用. 仅接受相同原始类, 完整签名和实际存在的指令地址. */
    public void addPositions(MethodFlow flow, String owner, String method, String source, String generated,
                             List<DexDecompiler.Position> positions) {
        if (!matches(flow) || !method.endsWith(descriptor)) {
            return;
        }
        int[] displayed = align(generated, source);
        if (displayed.length == 0) {
            return;
        }
        var indices = new HashMap<Integer, Integer>();
        for (int i = 0; i < blocks.length; i++) {
            int offset = flow.instructions().get(i).dexOffset();
            // 缺失或重复的代码单元地址不能唯一确定一条 DEX 指令.
            if (offset < 0 || indices.putIfAbsent(offset, i) != null) {
                return;
            }
        }
        var ordered = positions.stream().filter(p -> owner.equals(p.owner()) && method.equals(p.method()))
                .sorted(Comparator.comparingInt(DexDecompiler.Position::offset)).toList();
        for (var position : ordered) {
            if (position.row() >= 0 && position.row() < displayed.length) {
                Integer i = indices.get(position.offset());
                if (i != null) {
                    int row = displayed[position.row()];
                    rows.get(blocks[i]).put(row, new Line(row, true));
                }
            }
        }
    }

    // 过期或不同重载的快照不能按序号套到当前图上.
    private boolean matches(MethodFlow flow) {
        return blocks.length > 0 && flow.instructions().size() == blocks.length
                && flow.descriptor().equals(descriptor);
    }

    // 仅允许编辑器追加的注释和换行差异. 不按相同行数猜测不同版本的源码.
    private static int[] align(String generated, String source) {
        var actual = source.lines().toList();
        var expected = generated.lines().toList();
        int[] result = new int[expected.size()];
        int row = 0;
        for (int i = 0; i < expected.size(); i++) {
            String line = expected.get(i).stripTrailing();
            while (row < actual.size() && actual.get(row).stripLeading().startsWith("/* FXD:")
                    && !actual.get(row).stripTrailing().equals(line)) {
                row++;
            }
            if (row == actual.size() || !(actual.get(row).stripTrailing().equals(line)
                    || actual.get(row).startsWith(line + " // FXD:"))) {
                return new int[0];
            }
            result[i] = row++;
        }
        return row == actual.size() ? result : new int[0];
    }

    /** 补充没有地址信息的语句. 不把 DEX 调试行直接作为编辑器行号. */
    public void addStructure(MethodFlow flow, JavaFlowSource source) {
        if (!matches(flow)) {
            return;
        }
        var target = source.target();
        if (target == null || target.local() == null) {
            // Android 依赖缺失时 javac 可能无法解析描述符, 已验证的引擎位置仍可作为跳转目标.
            linkTransfers(flow, null);
            return;
        }
        var points = source.points();
        declaration = target.local().line() - 1;
        var implicitExit = linkImplicitExit(flow, source);
        if (rows.size() == 1) {
            points.forEach(point -> add(blocks[0], point.row()));
            return;
        }
        var exactRows = new HashSet<Integer>();
        rows.values().forEach(lines -> lines.values().stream().filter(Line::exact)
                .forEach(line -> exactRows.add(line.row())));
        linkBooleanReturn(flow, points, exactRows);
        var sites = new EnumMap<Kind, List<Integer>>(Kind.class);
        for (int i = 0; i < blocks.length; i++) {
            String op = flow.instructions().get(i).opcode();
            Kind kind = op.startsWith("if-") ? Kind.CONDITION : op.endsWith("-switch") ? Kind.SWITCH
                    : op.startsWith("return") ? Kind.RETURN : "throw".equals(op) ? Kind.THROW
                    : "move-exception".equals(op) ? Kind.CATCH : null;
            if (kind != null) {
                sites.computeIfAbsent(kind, _ -> new ArrayList<>()).add(i);
            }
        }
        // 多个分支的布局可能被重排. 只在数量相同且调试行顺序一致时按序配对.
        sites.forEach((kind, indices) -> {
            var matches = points.stream().filter(p -> p.kind() == kind).toList();
            if (indices.size() != matches.size() || indices.size() > 1 && !ordered(flow, indices)) {
                return;
            }
            for (int i = 0; i < indices.size(); i++) {
                Range block = blocks[indices.get(i)];
                int row = matches.get(i).row();
                // 转移被引擎重排时不允许推断覆盖或扩散已确定的语句归属.
                if (!exactRows.contains(row)) {
                    add(block, row);
                }
            }
            if (kind == Kind.SWITCH && indices.size() == 1) {
                addCases(flow.transfers().get(indices.getFirst()), points);
            }
        });
        completeBlocks(flow, points);
        linkTransfers(flow, implicitExit);
    }

    // 短路表达式折叠为唯一 return 后, D8 的 0/1 赋值和共享出口没有独立的 Java 语句.
    // 只接受同一调试行的前向分支, 且每个条件都已由引擎定位到这条 return.
    private void linkBooleanReturn(MethodFlow flow, List<JavaFlowSource.Point> points, Set<Integer> exactRows) {
        if (!descriptor.endsWith(")Z") || !flow.handlers().isEmpty() || points.size() != 1
                || points.getFirst().kind() != Kind.RETURN || exactRows.size() != 1
                || !exactRows.contains(points.getFirst().row())) {
            return;
        }
        var code = flow.instructions();
        int exit = code.size() - 1;
        if (exit < 4 || !"return".equals(code.getLast().opcode()) || !code.getLast().text().startsWith("return ")) {
            return;
        }
        String register = code.getLast().text().substring("return ".length());
        String zero = "const/4 " + register + ", 0";
        String one = "const/4 " + register + ", 1";
        String left = code.get(exit - 3).text();
        String right = code.get(exit - 1).text();
        if (!(zero.equals(left) && one.equals(right) || one.equals(left) && zero.equals(right))
                || !code.get(exit - 2).opcode().startsWith("goto")) {
            return;
        }
        int debug = code.getLast().debugLine();
        boolean[] reachable = new boolean[code.size()];
        reachable[0] = true;
        for (int i = 0; i <= exit; i++) {
            String op = code.get(i).opcode();
            if (!reachable[i] || debug <= 0 || code.get(i).debugLine() != debug) {
                return;
            }
            if (op.startsWith("goto") || op.startsWith("if-")) {
                var targets = flow.transfers().get(i);
                if (targets == null || targets.size() != (op.startsWith("goto") ? 1 : 2)) {
                    return;
                }
                for (var target : targets) {
                    if (target.index() <= i || target.index() > exit || target.index() == exit - 2
                            || (target.index() == exit) != (i == exit - 2)) {
                        return;
                    }
                    reachable[target.index()] = true;
                }
            } else if (i < exit) {
                reachable[i + 1] = true;
            }
            if (i < exit - 3 && !op.startsWith("goto") && (first(blocks[i]).filter(Line::exact).isEmpty()
                    || !(op.startsWith("if-") || op.equals("iget-boolean") || op.startsWith("add-int")
                    || op.startsWith("and-int")))) {
                return;
            }
        }
        int row = points.getFirst().row();
        for (var block : rows.keySet()) {
            if (rows.get(block).isEmpty()) {
                if (code.get(block.start()).opcode().startsWith("goto")) {
                    addSynthetic(block, row);
                } else {
                    add(block, row);
                }
            }
        }
    }

    // 仅补充已匹配方法的空构造器或末尾隐式返回. 显式 return 与异常出口不能借用方法结束行.
    private Range linkImplicitExit(MethodFlow flow, JavaFlowSource source) {
        var code = flow.instructions();
        var exit = blocks[blocks.length - 1];
        if (!"return-void".equals(code.getLast().opcode()) || !rows.get(exit).isEmpty()) {
            return null;
        }
        var target = source.target();
        if (rows.size() == 1 && source.points().isEmpty() && target.symbol() != null
                && "<init>".equals(target.symbol().name()) && code.size() == 2
                && code.getFirst().opcode().startsWith("invoke-direct")) {
            addSynthetic(exit, declaration);
            return exit;
        }
        if (exit.start() != blocks.length - 1 || target.local().endLine() < target.local().line()) {
            return null;
        }
        long returns = code.stream().filter(i -> "return-void".equals(i.opcode())).count();
        var explicit = source.points().stream().filter(p -> p.kind() == Kind.RETURN).toList();
        if (returns != explicit.size() + 1 || explicit.stream().anyMatch(p -> atRow(p.row()).isEmpty())) {
            return null;
        }
        addSynthetic(exit, target.local().endLine() - 1);
        return exit;
    }

    // 只沿唯一正常后继回传目标位置. 从精确行或已确认的隐式出口反向遍历, 无锚点的环不会入队.
    private void linkTransfers(MethodFlow flow, Range implicitExit) {
        var handlers = new HashSet<Integer>();
        flow.handlers().forEach(h -> handlers.add(h.handler()));
        var incoming = new HashMap<Range, List<Range>>();
        var queue = new ArrayDeque<Range>();
        for (Range block : rows.keySet()) {
            if (handlers.contains(block.start())) {
                continue;
            }
            if (block.equals(implicitExit) || first(block).filter(Line::exact).isPresent()) {
                queue.add(block);
                continue;
            }
            if (!rows.get(block).isEmpty()) {
                continue;
            }
            int last = block.end() - 1;
            if (flow.instructions().subList(block.start(), last).stream().anyMatch(i -> !"nop".equals(i.opcode()))) {
                continue;
            }
            String op = flow.instructions().get(last).opcode();
            var targets = flow.transfers().get(last);
            int next;
            if (op.startsWith("goto") && targets != null && targets.size() == 1) {
                next = targets.getFirst().index();
            } else if ("nop".equals(op) && targets == null) {
                next = block.end();
            } else {
                continue;
            }
            if (next >= 0 && next < blocks.length && blocks[next].start() == next) {
                incoming.computeIfAbsent(blocks[next], _ -> new ArrayList<>()).add(block);
            }
        }
        while (!queue.isEmpty()) {
            var target = queue.removeFirst();
            for (var block : incoming.getOrDefault(target, List.of())) {
                addSynthetic(block, first(target).orElseThrow().row());
                queue.add(block);
            }
        }
    }

    // 检查同类转移的原始行是否严格递增. 没有调试行时不猜测多个同类分支的顺序.
    private static boolean ordered(MethodFlow flow, List<Integer> indices) {
        int previous = 0;
        for (int i : indices) {
            int line = flow.instructions().get(i).debugLine();
            if (line <= previous) {
                return false;
            }
            previous = line;
        }
        return true;
    }

    // switch 常按与 Java 源码相反的物理顺序排列, 使用真实 case 键及默认后继.
    private void addCases(List<MethodFlow.Target> targets, List<JavaFlowSource.Point> points) {
        var cases = new HashMap<Integer, Range>();
        Range fallback = null;
        for (var target : targets) {
            Range block = blocks[target.index()];
            target.cases().forEach(key -> cases.put(key, block));
            if (target.fallback()) {
                fallback = block;
            }
        }
        for (var point : points) {
            if (point.kind() != Kind.CASE && point.kind() != Kind.DEFAULT) {
                continue;
            }
            Range block = point.kind() == Kind.DEFAULT ? fallback : cases.get(point.caseKey());
            if (block != null) {
                add(block, point.row());
                if (point.bodyRow() >= 0) {
                    add(block, point.bodyRow());
                }
            }
        }
    }

    // 同一调试行只有一个已知 Java 语句时, 为异常范围拆分出的块补充定位.
    private void completeBlocks(MethodFlow flow, List<JavaFlowSource.Point> points) {
        var ordinary = new ArrayList<Range>();
        // 由后向前补齐同一语句中被 try 边界拆开的直落块, 不跨条件跳转或汇合点.
        var targets = new HashSet<Integer>();
        flow.transfers().values().forEach(list -> list.forEach(t -> targets.add(t.index())));
        flow.handlers().forEach(h -> targets.add(h.handler()));
        for (var block : List.copyOf(rows.keySet()).reversed()) {
            if (!rows.get(block).isEmpty()) {
                continue;
            }
            int last = block.end() - 1;
            boolean straight = !flow.transfers().containsKey(last);
            if (!straight && !flow.instructions().get(last).opcode().startsWith("goto")) {
                continue;
            }
            if (flow.instructions().subList(block.start(), block.end()).stream()
                    .allMatch(i -> "nop".equals(i.opcode()) || i.opcode().startsWith("goto"))) {
                continue;
            }
            if (straight && block.end() < blocks.length && !targets.contains(block.end())) {
                Range next = blocks[block.end()];
                int debug = debugLine(flow, block);
                if (debug > 0 && debug == debugLine(flow, next) && rows.get(next).size() == 1) {
                    add(block, first(next).orElseThrow().row());
                    continue;
                }
            }
            ordinary.add(block);
        }
        if (ordinary.size() == 1) {
            var statements = points.stream().filter(p -> p.kind() == Kind.STATEMENT && atRow(p.row()).isEmpty())
                    .limit(2).toList();
            if (statements.size() == 1) {
                add(ordinary.getFirst(), statements.getFirst().row());
            }
        }
    }

    // 只有块内所有指令共享原始行时才可用作补充证据.
    private static int debugLine(MethodFlow flow, Range block) {
        int line = flow.instructions().get(block.start()).debugLine();
        for (int i = block.start() + 1; i < block.end(); i++) {
            if (flow.instructions().get(i).debugLine() != line) {
                return -1;
            }
        }
        return line;
    }

    // 跳板可以双向定位到目标, 但不能借用目标的精确标记.
    private void addSynthetic(Range block, int row) {
        rows.get(block).putIfAbsent(row, new Line(row, Origin.SYNTHETIC));
    }

    // 引擎位置始终优先于推断位置.
    private void add(Range block, int row) {
        rows.get(block).putIfAbsent(row, new Line(row, false));
    }

    /** 获取块的首选源码行, 没有可靠锚点时留空. */
    public Optional<Line> first(Range block) {
        var lines = rows.get(block).values();
        return lines.stream().filter(Line::exact).findFirst()
                .or(() -> lines.stream().min(Comparator.comparingInt(Line::row)));
    }

    // 反查时展示用户点击的语句, 不把块内其他行改成块首行.
    Optional<Line> lineAt(Range block, int row) {
        var line = rows.get(block).get(row);
        if (line == null && row >= 0 && row == declaration && block.start() == 0) {
            return Optional.of(new Line(row, Origin.SYNTHETIC));
        }
        return Optional.ofNullable(line);
    }

    /** 同一行可能承载多个块, 保留全部匹配. */
    public List<Range> atRow(int row) {
        return rows.keySet().stream().filter(block -> lineAt(block, row).isPresent()).toList();
    }

    /** 从方法内的零基 Smali 指令序号定位其唯一基本块. */
    public List<Range> atInstruction(int index) {
        return index < 0 || index >= blocks.length ? List.of() : List.of(blocks[index]);
    }
}

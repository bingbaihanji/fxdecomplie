package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.decompile.DecompilerRunner;
import com.bingbaihanji.soka.ui.graph.CfgSourceMap;
import com.bingbaihanji.soka.ui.hex.highlight.DexHexLayout;
import com.bingbaihanji.soka.ui.hex.highlight.DexHexLayout.Instruction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/** 将已校验的整类行表与文件中的真实指令相交, 不采用结构猜测或调试行 */
final class DexHexSource {
    // 禁止实例化
    private DexHexSource() {
        throw new AssertionError();
    }

    /** 同一行内连续的指令序号区间 */
    record Link(String method, int start, int end, int row) {
    }

    // 按选定行或原始指令查找, 返回多项时调用方不得默认跳到第一项
    static List<Link> find(CodeViewContext context, DexHexLayout layout, String source, int row, Instruction target) {
        String path = context.classInternalName();
        String owner = ClassNameUtil.normalizeInternalName(path);
        var engine = context.openFile().engine();
        var options = DecompilerOptions.forEngine(AppConfig.getInstance(), engine);
        if (context.optionsHash() != null && !context.optionsHash().isBlank()
                && !context.optionsHash().equals(DecompilerOptions.hash(options))) {
            return List.of();
        }
        var mapping = DecompilerRunner.dexSourceMap(context.workspace(), path, engine, options);
        if (mapping.isEmpty()) {
            return List.of();
        }
        var map = mapping.get();
        String generated = RenameService.applyRenames(map.source(), context.workspaceHash(), owner, engine);
        int[] displayed = CfgSourceMap.align(generated, source);
        if (displayed.length == 0) {
            return List.of();
        }
        var bodies = layout.methods();
        var matches = new TreeSet<>(Comparator.comparing(Link::method).thenComparingInt(Link::start)
                .thenComparingInt(Link::row));
        for (var pos : map.positions()) {
            if (!owner.equals(pos.owner()) || pos.row() < 0 || pos.row() >= displayed.length) {
                continue;
            }
            int line = displayed[pos.row()];
            if (target != null) {
                if (pos.method().equals(target.method()) && pos.offset() == target.pc()) {
                    matches.add(new Link(target.method(), target.index(), target.index() + 1, line));
                }
            } else if (line == row) {
                var body = bodies.get(pos.method());
                if (body != null) {
                    int index = indexAt(body, pos.offset());
                    if (index >= 0) {
                        matches.add(new Link(pos.method(), index, index + 1, line));
                    }
                }
            }
        }
        List<Link> ranges = new ArrayList<>();
        for (Link match : matches) {
            if (!ranges.isEmpty()) {
                var prev = ranges.getLast();
                var body = bodies.get(match.method());
                if (prev.method().equals(match.method()) && prev.end() == match.start()
                        && body.get(prev.end() - 1).end() == body.get(match.start()).start()) {
                    ranges.set(ranges.size() - 1, new Link(match.method(), prev.start(), match.end(), match.row()));
                    continue;
                }
            }
            ranges.add(match);
        }
        return ranges;
    }

    // 只匹配实际指令起点
    private static int indexAt(List<Instruction> body, int pc) {
        int low = 0;
        int high = body.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int value = body.get(mid).pc();
            if (value == pc) {
                return mid;
            }
            if (value < pc) {
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return -1;
    }
}

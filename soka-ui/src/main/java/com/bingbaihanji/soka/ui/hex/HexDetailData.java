package com.bingbaihanji.soka.ui.hex;

import com.bingbaihanji.soka.ui.hex.analyzer.DataAnalyzer.Result;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.bingbaihanji.soka.ui.hex.model.PatternModel.Region;
import com.bingbaihanji.soka.util.i18n.I18nUtil;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

/** 两种布局和剪贴板共用同一份字节快照, 不持有原始文件或工作区 */
record HexDetailData(long address, long start, long end, List<String> bytes, String ascii, int raw,
                     String path, List<Region> regions, List<Result> results) {
    // 预览始终从焦点字节开始, 最多两行
    static final int COLUMNS = 16;
    private static final HexFormat HEX = HexFormat.of().withUpperCase();

    // 只对实际读到的字节执行一次解析, 文件末尾不补零
    static Optional<HexDetailData> read(HexDataProvider provider, PatternModel patterns, long address,
                                        long start, long end) {
        if (provider == null || address < 0 || address >= provider.getSize()) {
            return Optional.empty();
        }
        byte[] buffer = new byte[(int) Math.min(COLUMNS * 2, provider.getSize() - address)];
        int count = provider.read(address, buffer, 0, buffer.length);
        if (count <= 0) {
            return Optional.empty();
        }
        byte[] preview = count == buffer.length ? buffer : Arrays.copyOf(buffer, count);
        var bytes = IntStream.range(0, count).mapToObj(i -> HEX.toHexDigits(preview[i])).toList();
        var ascii = new StringBuilder(count);
        for (byte value : preview) {
            ascii.append(value >= 32 && value < 127 ? (char) value : '.');
        }
        String path = patterns == null ? null : patterns.getPathAt(address);
        List<Region> regions = patterns == null ? List.of() : patterns.getRegionsAt(address);
        var results = HexViewController.getInstance().analyze(address, preview, 0, count);
        return Optional.of(new HexDetailData(address, start, end, bytes, ascii.toString(), preview[0] & 255,
                path == null || path.isBlank() ? tr("none") : path, List.copyOf(regions), List.copyOf(results)));
    }

    // 统一详情界面的本地化入口
    static String tr(String name, Object... args) {
        return I18nUtil.getString("hex.details." + name, args);
    }

    // 偏移至少八位, 不截断长地址
    static String offset(long address) {
        return "0x%08X".formatted(address);
    }

    // 保留字节前导零
    String binary() {
        return Integer.toBinaryString(raw | 256).substring(1);
    }

    // 选区是原文件的完整范围, 不裁剪到预览长度
    String selection() {
        return start >= 0 && end >= start ? offset(start) + " - " + offset(end) : tr("none");
    }

    // 结构说明不按布局截断
    static String describe(Region region) {
        return "[" + offset(region.address()) + " + " + region.size() + "] "
                + (region.description() == null ? "" : region.description());
    }

    // 复制仍使用原始分析器顺序和完整精度, 不依赖当前选择的分类
    String plainText() {
        var text = new StringBuilder();
        text.append(tr("offset")).append(": ").append(offset(address)).append(" (").append(address).append(")\n");
        text.append(tr("byte")).append(": 0x").append(bytes.getFirst()).append("  dec=").append(raw)
                .append("  bin=").append(binary()).append("  ASCII='").append(ascii.charAt(0)).append("'\n");
        text.append(tr("selection")).append(": ").append(selection());
        if (start >= 0 && end >= start) {
            text.append(" (").append(end - start + 1).append(" bytes)");
        }
        text.append('\n').append(tr("region")).append(": ").append(path).append("\n\n");
        text.append(tr("preview")).append(":\n");
        for (int row = 0; row < bytes.size(); row += COLUMNS) {
            int limit = Math.min(row + COLUMNS, bytes.size());
            text.append("%08X  %-48s ".formatted(address + row, String.join(" ", bytes.subList(row, limit))))
                    .append(ascii, row, limit).append('\n');
        }
        text.append('\n').append(tr("regions")).append(":\n");
        if (regions.isEmpty()) {
            text.append("  ").append(tr("none")).append('\n');
        }
        for (Region region : regions) {
            text.append("  ").append(region.name()).append(' ').append(describe(region)).append('\n');
        }
        text.append('\n').append(tr("analysis")).append(":\n");
        if (results.isEmpty()) {
            text.append("  ").append(tr("none")).append('\n');
        }
        for (Result result : results) {
            text.append("  ").append(result.label()).append(": ").append(result.value()).append('\n');
        }
        return text.toString();
    }
}

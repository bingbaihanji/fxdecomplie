package com.bingbaihanji.soka.ui.hex.tooltip;

import com.bingbaihanji.soka.ui.hex.HexDataProvider;
import com.bingbaihanji.soka.ui.hex.HexViewConfig;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.bingbaihanji.soka.ui.hex.util.HexFonts;
import com.bingbaihanji.soka.ui.hex.util.HexViewMetrics;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.geometry.VPos;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.Text;
import javafx.scene.text.TextAlignment;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 渲染精简的悬停信息, 完整分析仅在详情窗口执行 */
public final class HexTooltipRenderer {
    private static final double PAD = 7;
    private static final double LINE = 18;
    private static final double GAP_X = 16;
    private static final double GAP_Y = 24;
    private static final Font FONT = HexFonts.firaCodeLight(12);
    private static final Font LABEL = Font.font(12);
    private static final Color ACCENT = Color.web("#77cfff");
    private static final Color TEXT = Color.web("#e1e6eb");
    private static final Color REGION = Color.web("#ffcf80");

    // 禁止实例化
    private HexTooltipRenderer() {
        throw new AssertionError();
    }

    /** 优先右下, 空间不足时翻转或减少行数, 不覆盖鼠标所在行 */
    public static double draw(GraphicsContext gc, double mouseX, double mouseY, long address,
                              HexDataProvider provider, PatternModel patterns, HexViewMetrics metrics,
                              double width, double height, HexViewConfig config) {
        if (address < 0 || address >= provider.getSize()) {
            return 0;
        }
        byte[] bytes = new byte[4];
        int n = provider.read(address, bytes, 0, (int) Math.min(4, provider.getSize() - address));
        if (n <= 0) {
            return 0;
        }
        Row header = new Row(I18nUtil.getString("hex.hover.order"), ACCENT);
        List<Row> rows = rows(address, patterns, bytes, n, header);
        double gap = Math.max(GAP_Y, metrics.getRowHeight());
        double below = height - mouseY - gap - PAD;
        double above = mouseY - gap - PAD;
        double full = rows.size() * LINE + 2 * PAD;
        boolean down = below >= full || below >= above;
        int count = Math.min(rows.size(), (int) ((Math.max(above, below) - 2 * PAD) / LINE));
        if (count < 1 || width < 100) {
            return 0;
        }
        Text measure = new Text();
        measure.setFont(FONT);
        double boxWidth = 0;
        for (int i = 0; i < count; i++) {
            measure.setFont(rows.get(i).font());
            measure.setText(rows.get(i).text());
            boxWidth = Math.max(boxWidth, measure.getLayoutBounds().getWidth() + 2 * PAD);
        }
        boxWidth = Math.min(Math.min(width - 2 * PAD, 505), boxWidth);
        double boxHeight = count * LINE + 2 * PAD;
        double x = mouseX + GAP_X;
        if (x + boxWidth > width - PAD) {
            x = Math.max(PAD, mouseX - GAP_X - boxWidth);
        }
        double y = down ? mouseY + gap : mouseY - gap - boxHeight;
        gc.save();
        boolean light = config.background().getBrightness() > 0.65;
        gc.setFill(config.background().interpolate(config.foreground(), 0.05));
        gc.fillRoundRect(x, y, boxWidth, boxHeight, 8, 8);
        gc.setStroke(Color.web("#42818d"));
        gc.setLineWidth(1);
        gc.strokeRoundRect(x, y, boxWidth, boxHeight, 8, 8);
        gc.setFont(FONT);
        gc.setTextBaseline(VPos.TOP);
        gc.setTextAlign(TextAlignment.LEFT);
        for (int i = 0; i < count; i++) {
            Row row = rows.get(i);
            gc.setFont(row.font());
            measure.setFont(row.font());
            Color ink = row.color() == REGION ? Color.web("#794507") : Color.web("#105889");
            gc.setFill(row.color() == TEXT ? config.foreground() : light ? ink : row.color());
            if (row == header) {
                String[] columns = row.text().split(" +");
                measure.setFont(FONT);
                measure.setText("0");
                double cell = measure.getLayoutBounds().getWidth();
                for (int k = 0; k < columns.length && k < 3; k++) {
                    double offset = k == 0 ? 0 : (k == 1 ? 12 : 26) * cell;
                    if (offset + 32 <= boxWidth - PAD * 2) {
                        gc.fillText(columns[k], x + PAD + offset, y + PAD + i * LINE);
                    }
                }
            } else {
                gc.fillText(fit(measure, row.text(), boxWidth - 2 * PAD), x + PAD, y + PAD + i * LINE);
            }
        }
        gc.restore();
        return boxHeight;
    }

    // 长结构说明按实际字体宽度截断, 不压缩字体
    private static String fit(Text measure, String value, double width) {
        measure.setText(value);
        if (measure.getLayoutBounds().getWidth() <= width) {
            return value;
        }
        int low = 0;
        int high = value.length();
        while (low + 1 < high) {
            int mid = (low + high) >>> 1;
            measure.setText(value.substring(0, mid) + "…");
            if (measure.getLayoutBounds().getWidth() <= width) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return value.substring(0, low) + "…";
    }

    // 只解释已读到的完整整数, 不用零补齐文件尾部
    private static List<Row> rows(long address, PatternModel patterns, byte[] bytes, int n, Row header) {
        List<Row> rows = new ArrayList<>();
        int raw = Byte.toUnsignedInt(bytes[0]);
        String bits = Integer.toBinaryString(raw | 256).substring(1);
        char ascii = raw >= 32 && raw < 127 ? (char) raw : '·';
        rows.add(new Row(String.format(Locale.ROOT, "0x%08X  %02X  %s  '%c'", address, raw, bits, ascii), ACCENT));
        rows.add(new Row("Int8: " + bytes[0] + "     UInt8: " + raw, TEXT));
        var regions = patterns.getRegionsAt(address);
        if (!regions.isEmpty()) {
            var r = regions.getFirst();
            rows.add(new Row(String.format("%s [0x%X - 0x%X]", r.name(), r.address(), r.address() + r.size() - 1), REGION));
            if (r.description() != null) {
                rows.add(new Row(r.description(), REGION));
            }
        }
        if (regions.size() > 1) {
            var outer = regions.getLast();
            if (outer.description() != null) {
                rows.add(new Row(outer.description(), REGION));
            }
        }
        if (n >= 2) {
            rows.add(header);
            var le = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            var be = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
            rows.add(pair("Int16", le.getShort(0), be.getShort(0)));
            rows.add(pair("UInt16", le.getShort(0) & 0xffff, be.getShort(0) & 0xffff));
            if (n >= 4) {
                rows.add(pair("Int32", le.getInt(0), be.getInt(0)));
                rows.add(pair("UInt32", Integer.toUnsignedLong(le.getInt(0)), Integer.toUnsignedLong(be.getInt(0))));
            }
        }
        rows.add(new Row(I18nUtil.getString("hex.hover.more"), ACCENT));
        return rows;
    }

    // 对齐大小端两列
    private static Row pair(String type, long le, long be) {
        return new Row(String.format(Locale.ROOT, "%-12s%-14d%d", type, le, be), TEXT);
    }

    /** 单行提示及前景色 */
    private record Row(String text, Color color) {
        // 内嵌 Fira Code 没有中文字形, 非 ASCII 行使用可回退的系统字体
        private Font font() {
            return text.chars().anyMatch(c -> c > 255) ? LABEL : FONT;
        }
    }
}

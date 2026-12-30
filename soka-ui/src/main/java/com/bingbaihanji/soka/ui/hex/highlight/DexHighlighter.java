package com.bingbaihanji.soka.ui.hex.highlight;

import com.bingbaihanji.soka.ui.hex.ByteArrayProvider;
import com.bingbaihanji.soka.ui.hex.HexDataProvider;
import com.bingbaihanji.soka.ui.hex.HexViewController;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.bingbaihanji.soka.util.i18n.I18nUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;

/** 按标准单文件 DEX 的头和 map_list 标注区段, 不扫描全部类的方法体 */
public final class DexHighlighter implements BuiltinHighlighter {
    private static final int HEADER_SIZE = 112;
    private static final String[] TABLES = {"string_ids", "type_ids", "proto_ids", "field_ids", "method_ids",
            "class_defs"};
    private static final int[] WIDTHS = {4, 4, 12, 8, 8, 32};

    /** 返回格式标识 */
    @Override
    public String getName() {
        return "DEX";
    }

    /** 只探测魔数, 表结构另行校验 */
    @Override
    public boolean matches(HexDataProvider provider) {
        byte[] magic = new byte[8];
        return provider.read(0, magic, 0, 8) == 8 && magic[0] == 'd' && magic[1] == 'e'
                && magic[2] == 'x' && magic[3] == '\n' && magic[7] == 0;
    }

    /** 格式不支持时仍允许查看原始字节 */
    @Override
    public void highlight(HexDataProvider provider, PatternModel model) {
        if (provider instanceof ByteArrayProvider bytes) {
            describe(bytes.buffer().order(ByteOrder.LITTLE_ENDIAN), model);
        }
    }

    // 标准 DEX 035 至 040 使用相同的头长度, 不把 041 容器当作单文件解析
    static boolean describe(ByteBuffer data, PatternModel model) {
        var colors = HexViewController.getInstance();
        int size = data.limit();
        if (size < 8 || data.getInt(0) != 0x0a786564 || data.get(7) != 0) {
            return invalid(model, 0, size);
        }
        if (data.get(4) != '0' || !(data.get(5) == '3' && (data.get(6) == '5'
                || data.get(6) >= '7' && data.get(6) <= '9') || data.get(5) == '4' && data.get(6) == '0')) {
            model.addRegion(new PatternModel.Region(0, 8, "DEX", I18nUtil.getString("hex.unsupportedDex"),
                    colors.getUnknownColor(), null));
            return false;
        }
        if (size < HEADER_SIZE
                || data.getInt(32) != size || data.getInt(36) != HEADER_SIZE || data.getInt(40) != 0x12345678) {
            return invalid(model, 0, size);
        }
        model.addRegion(new PatternModel.Region(0, 8, "magic", "DEX 0" + (char) data.get(5) + (char) data.get(6),
                colors.getMagicColor(), "header"));
        model.addRegion(new PatternModel.Region(8, 4, "checksum", "Adler-32", colors.getVersionColor(), "header"));
        model.addRegion(new PatternModel.Region(12, 20, "signature", "SHA-1", colors.getVersionColor(), "header"));
        String[] names = {"file_size", "header_size", "endian_tag", "link_size", "link_off", "map_off",
                "string_ids_size", "string_ids_off", "type_ids_size", "type_ids_off", "proto_ids_size", "proto_ids_off",
                "field_ids_size", "field_ids_off", "method_ids_size", "method_ids_off", "class_defs_size", "class_defs_off",
                "data_size", "data_off"};
        for (int i = 0; i < names.length; i++) {
            int p = 32 + 4 * i;
            model.addRegion(new PatternModel.Region(p, 4, names[i], String.format("0x%08X", data.getInt(p)),
                    colors.getAccessColor(), "header"));
        }
        long previousEnd = HEADER_SIZE;
        for (int i = 0; i < TABLES.length; i++) {
            int count = data.getInt(56 + 8 * i);
            int start = data.getInt(60 + 8 * i);
            if (count == 0 && start == 0) {
                continue;
            }
            long length = (long) count * WIDTHS[i];
            if (count <= 0 || start < previousEnd || start % 4 != 0 || length > size - start) {
                return invalid(model, 56 + 8 * i, 8);
            }
            model.addRegion(new PatternModel.Region(start, length, TABLES[i], count + " × " + WIDTHS[i] + " B",
                    colors.getPoolColor(), null));
            previousEnd = start + length;
        }
        int map = data.getInt(52);
        int start = data.getInt(108);
        if (start < previousEnd || data.getInt(104) != size - start || map < start || map > size - 4 || map % 4 != 0) {
            return invalid(model, 52, 4);
        }
        int count = data.getInt(map);
        if (count < 1 || count > 256 || count > (size - map - 4) / 12) {
            return invalid(model, map, 4);
        }
        model.addRegion(new PatternModel.Region(map, 4 + count * 12L, "map_list", "size: " + count,
                colors.getInterfaceColor(), null));
        // 先核对整张目录, 避免损坏的条目覆盖已验证的头部或标错指令所在区段.
        var types = new HashSet<Integer>();
        int previous = -1;
        for (int i = 0; i < count; i++) {
            int p = map + 4 + 12 * i;
            int type = Short.toUnsignedInt(data.getShort(p));
            int entries = data.getInt(p + 4);
            int offset = data.getInt(p + 8);
            int end = i + 1 == count ? size : data.getInt(p + 20);
            if (!types.add(type) || offset <= previous || offset >= end || end > size || entries <= 0
                    || !validSection(data, type, entries, offset, end)) {
                return invalid(model, p, 12);
            }
            previous = offset;
        }
        if (!types.contains(0) || !types.contains(0x1000)) {
            return invalid(model, map, 4);
        }
        for (int i = 0; i < TABLES.length; i++) {
            if (data.getInt(56 + i * 8) != 0 && !types.contains(i + 1)) {
                return invalid(model, map, 4);
            }
        }
        for (int i = 0; i < count; i++) {
            int p = map + 4 + 12 * i;
            int type = Short.toUnsignedInt(data.getShort(p));
            int offset = data.getInt(p + 8);
            int end = i + 1 == count ? size : data.getInt(p + 20);
            String name = switch (type) {
                case 0 -> "header";
                case 1, 2, 3, 4, 5, 6 -> TABLES[type - 1];
                case 7 -> "call_site_ids";
                case 8 -> "method_handles";
                case 0x1000 -> "map_list";
                case 0x1001 -> "type_list";
                case 0x1002 -> "annotation_set_ref_list";
                case 0x1003 -> "annotation_set_item";
                case 0x2000 -> "class_data_item";
                case 0x2001 -> "code_item";
                case 0x2002 -> "string_data_item";
                case 0x2003 -> "debug_info_item";
                case 0x2004 -> "annotation_item";
                case 0x2005 -> "encoded_array_item";
                case 0x2006 -> "annotations_directory_item";
                default -> String.format("type_0x%04X", type);
            };
            String label = name + " × " + data.getInt(p + 4);
            model.addRegion(new PatternModel.Region(p, 12, "map[" + i + "]", label + " @0x"
                    + Integer.toHexString(offset), colors.getInterfaceColor(), "map_list"));
            if (type > 6 && type != 0x1000) {
                model.addRegion(new PatternModel.Region(offset, end - offset, name, label,
                        type == 0x2001 ? colors.getMethodColor() : colors.getAttributeColor(), null));
            }
        }
        return true;
    }

    // 固定大小的表必须与 header 一致且不能跨入下一区段, 可变长度项只能位于数据区.
    private static boolean validSection(ByteBuffer data, int type, int count, int offset, int end) {
        if (type == 0) {
            return offset == 0 && count == 1 && end >= HEADER_SIZE;
        }
        if (type <= TABLES.length) {
            int header = 56 + (type - 1) * 8;
            return data.getInt(header) == count && data.getInt(header + 4) == offset
                    && (long) count * WIDTHS[type - 1] <= end - offset;
        }
        if (type == 7 || type == 8) {
            return offset % 4 == 0 && (long) count * (type == 7 ? 4 : 8) <= end - offset;
        }
        if (type == 0x1000) {
            return offset == data.getInt(52) && count == 1 && 4 + 12L * data.getInt(offset) <= end - offset;
        }
        return offset >= data.getInt(108) && count <= end - offset;
    }

    // 只标注确定不可靠的范围
    private static boolean invalid(PatternModel model, int pos, int length) {
        model.addRegion(new PatternModel.Region(pos, length, "DEX", I18nUtil.getString("hex.invalid"),
                HexViewController.getInstance().getUnknownColor(), null));
        return false;
    }
}

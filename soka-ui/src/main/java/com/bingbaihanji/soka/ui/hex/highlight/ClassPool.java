package com.bingbaihanji.soka.ui.hex.highlight;

import com.bingbaihanji.soka.ui.hex.HexDataProvider;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;

/** 保存常量池位置和有界的符号预览, 支持向前引用且不递归追踪未知引用 */
final class ClassPool {
    private final long[] offsets;
    private final int[] tags;
    private final String[] strings;
    private final HexDataProvider provider;

    // 常量池索引从 1 开始, 0 和双槽尾部保持未定义
    ClassPool(HexDataProvider provider, int count) {
        this.provider = provider;
        offsets = new long[count];
        tags = new int[count];
        strings = new String[count];
    }

    // 仅记录已经通过边界校验的常量
    void add(int index, long pos, int tag, int size) {
        tags[index] = tag;
        offsets[index] = pos;
        if (tag == 1) {
            strings[index] = decode(pos + 1, size - 1);
        }
    }

    // 常量池使用带两字节长度的 Modified UTF-8, 不等同于 UTF-8
    private String decode(long pos, int size) {
        byte[] data = new byte[size];
        if (provider.read(pos, data, 0, size) != size) {
            return "?";
        }
        try (var input = new DataInputStream(new ByteArrayInputStream(data))) {
            String text = input.readUTF();
            if (text.length() > 120) {
                text = text.substring(0, 120) + "…";
            }
            return text.replace("\0", "\\0").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        } catch (IOException malformed) {
            return "<invalid Modified UTF-8>";
        }
    }

    // 读取已知常量的索引分量
    private int ref(int index, int delta) {
        byte[] data = new byte[2];
        return provider.read(offsets[index] + delta, data, 0, 2) == 2
                ? (data[0] & 255) << 8 | (data[1] & 255) : 0;
    }

    // 检查引用种类, 不将任意常量当作名称
    private int tag(int index) {
        return index > 0 && index < tags.length ? tags[index] : 0;
    }

    // 获取名称或描述符
    String utf(int index) {
        return tag(index) == 1 ? strings[index] : "?";
    }

    // 解析名称及类型对
    private String nameAndType(int index) {
        return tag(index) == 12 ? utf(ref(index, 1)) + ":" + utf(ref(index, 3)) : "?";
    }

    // 解析类的内部名
    String className(int index) {
        return tag(index) == 7 ? utf(ref(index, 1)) : "?";
    }

    // 限定成员引用层数, 损坏的常量池不会形成递归
    private String member(int index) {
        return switch (tag(index)) {
            case 9, 10, 11 -> className(ref(index, 1)) + "." + nameAndType(ref(index, 3));
            default -> "?";
        };
    }

    // 生成引用目标的说明, 动态常量的首个索引不是常量池引用
    String describe(int index) {
        return switch (tag(index)) {
            case 1 -> utf(index);
            case 7, 8, 16, 19, 20 -> utf(ref(index, 1));
            case 9, 10, 11 -> member(index);
            case 12 -> nameAndType(index);
            case 15 -> member(ref(index, 2));
            case 17, 18 -> nameAndType(ref(index, 3));
            default -> "";
        };
    }
}

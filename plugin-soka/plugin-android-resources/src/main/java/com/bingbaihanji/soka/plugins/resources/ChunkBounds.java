package com.bingbaihanji.soka.plugins.resources;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 在解析库按不可信计数分配对象之前核对块边界和工作量. */
final class ChunkBounds {
    // 限制解码后的对象数量, 包括稀疏表和字符串偏移.
    private static final int MAX_ITEMS = 2_000_000;

    // 限制 XML 递归解析深度.
    private static final int MAX_XML_DEPTH = 256;

    // 禁止实例化.
    private ChunkBounds() {
        throw new AssertionError();
    }

    /** 校验表或二进制 XML, 仅资源包允许嵌套表块. */
    static void check(byte[] bytes, int type) throws IOException {
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 8 || data.getShort(0) != type || data.getInt(4) != bytes.length) {
            throw new IOException("资源块头无效");
        }
        scan(data, 0, bytes.length, 0, MAX_ITEMS);
    }

    // 逐级验证偏移和长度, 防止整数溢出或零长块.
    private static int scan(ByteBuffer data, int start, int end, int depth, int budget) throws IOException {
        int elements = 0;
        for (int at = start; at < end;) {
            if (end - at < 8 || --budget < 0) {
                throw new IOException("资源块截断或超限");
            }
            int type = Short.toUnsignedInt(data.getShort(at));
            int header = Short.toUnsignedInt(data.getShort(at + 2));
            int size = data.getInt(at + 4);
            if (header < 8 || size < header || size > end - at) {
                throw new IOException("资源块长度无效");
            }
            if ((type == 0x102 && ++elements > MAX_XML_DEPTH) || (type == 0x103 && --elements < 0)) {
                throw new IOException("资源元素嵌套无效");
            }
            if (type == 2 || type == 3 || type == 0x200) {
                if (depth > 1 || (type == 0x200) != (depth == 1)) {
                    throw new IOException("资源包嵌套无效");
                }
                budget = scan(data, at + header, at + size, depth + 1, budget);
            } else if (type == 1 || type == 0x201 || type == 0x202) {
                if (header < (type == 1 ? 28 : 16)) {
                    throw new IOException("资源计数块截断");
                }
                int count = data.getInt(at + (type == 1 ? 8 : 12));
                int width = type == 0x201 && (data.get(at + 9) & 2) != 0 ? 2 : 4;
                if (count < 0 || count > (size - header) / width || count > budget) {
                    throw new IOException("资源条目数无效");
                }
                budget -= count;
                if (type == 1 && (Integer.compareUnsigned(data.getInt(at + 12), count) > 0
                        || data.getInt(at + 12) > (size - header) / 4 - count)) {
                    throw new IOException("字符串样式数无效");
                }
            }
            at += size;
        }
        if (elements != 0) {
            throw new IOException("资源元素未闭合");
        }
        return budget;
    }
}

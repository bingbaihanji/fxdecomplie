package com.bingbaihanji.bdec.dex;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/** 读取小端 code_item 的异常表, 按保护区间和捕获顺序展开共享处理器. */
final class DexTryTable {
    // 每个区间至少对应一个分支. 编码分支和展开后的分支分别受此上限约束.
    private static final int MAX_HANDLERS = 4_096;
    // try_item 由一个 uint 和两个 ushort 组成.
    private static final int TRY_BYTES = 8;

    /** 尚未绑定保护区间的捕获分支, type 为 null 表示兜底. */
    private record Clause(int target, String type) {}

    // 禁止实例化.
    private DexTryTable() {
        throw new AssertionError();
    }

    /** unitsEnd 为指令数组末尾的绝对字节偏移, 保护区间和跳转目标均以代码单元计. */
    static List<DexCode.Handler> read(ByteBuffer dex, int unitsEnd, int unitsCount, int tries,
                                      IntFunction<String> owner) {
        require(dex != null && owner != null && unitsEnd >= 0 && unitsEnd <= dex.limit());
        require(unitsCount >= 0 && tries >= 0 && tries <= unitsCount && tries <= MAX_HANDLERS);
        if (tries == 0) {
            return List.of();
        }
        // 类型解析可能移动原始缓冲区的游标, 定长表和变长表各自使用独立视图.
        ByteBuffer ranges = dex.duplicate().order(ByteOrder.LITTLE_ENDIAN).position(unitsEnd);
        if ((unitsCount & 1) != 0) {
            require(ranges.remaining() >= 2 && ranges.getChar() == 0);
        }
        require(tries <= ranges.remaining() / TRY_BYTES);
        ByteBuffer handlers = ranges.duplicate().position(ranges.position() + tries * TRY_BYTES);
        Map<Integer, List<Clause>> byOffset = readHandlers(handlers, unitsCount, owner);
        var result = new ArrayList<DexCode.Handler>(tries);
        int previousEnd = 0;
        for (int i = 0; i < tries; i++) {
            int start = ranges.getInt();
            int length = ranges.getChar();
            int offset = ranges.getChar();
            // 先做减法检查, 同时排除高位为 1 的无符号起点和区间末端溢出.
            require(start >= previousEnd && length > 0 && start <= unitsCount - length);
            int end = start + length;
            List<Clause> clauses = byOffset.get(offset);
            require(clauses != null && clauses.size() <= MAX_HANDLERS - result.size());
            for (Clause clause : clauses) {
                result.add(new DexCode.Handler(start, end, clause.target(), clause.type()));
            }
            previousEnd = end;
        }
        return List.copyOf(result);
    }

    // 偏移以列表长度字段的首字节为基准, 只登记顺序解码得到的处理器起点.
    private static Map<Integer, List<Clause>> readHandlers(ByteBuffer cursor, int unitsCount,
                                                            IntFunction<String> owner) {
        int base = cursor.position();
        int count = leb(cursor, false);
        require(count > 0 && count <= MAX_HANDLERS && count <= cursor.remaining() / 2);
        var handlers = new HashMap<Integer, List<Clause>>();
        int remaining = MAX_HANDLERS;
        for (int i = 0; i < count; i++) {
            int offset = cursor.position() - base;
            int size = leb(cursor, true);
            // 非正数还需要一个兜底地址. 先限制范围, 避免对 Integer.MIN_VALUE 取绝对值.
            require(size > -remaining && size <= remaining);
            int typed = Math.abs(size);
            int total = typed + (size <= 0 ? 1 : 0);
            require(cursor.remaining() >= typed + total);
            remaining -= total;
            var clauses = new ArrayList<Clause>(total);
            var types = new HashSet<String>();
            for (int j = 0; j < typed; j++) {
                int index = leb(cursor, false);
                require(index < 0xffff);
                String type = resolve(owner, index);
                // 不同索引也可能指向同一个类型, 按解析后的内部名判重.
                require(type != null && !type.isEmpty() && types.add(type));
                clauses.add(new Clause(target(cursor, unitsCount), type));
            }
            if (size <= 0) {
                clauses.add(new Clause(target(cursor, unitsCount), null));
            }
            handlers.put(offset, clauses);
        }
        return handlers;
    }

    // 类型表越界和描述符截断也属于无效输入.
    private static String resolve(IntFunction<String> owner, int index) {
        try {
            return owner.apply(index);
        } catch (IndexOutOfBoundsException | BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 处理器入口不得指向指令数组之后的首个位置.
    private static int target(ByteBuffer cursor, int unitsCount) {
        int address = leb(cursor, false);
        require(address < unitsCount);
        return address;
    }

    // 最多读取五字节, 用 long 保留高位并在符号扩展后检查溢出和冗余编码.
    private static int leb(ByteBuffer cursor, boolean signed) {
        long value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            require(cursor.hasRemaining());
            int b = Byte.toUnsignedInt(cursor.get());
            value |= (long) (b & 0x7f) << shift;
            if (b >= 0x80) {
                continue;
            }
            if (signed && (b & 0x40) != 0) {
                value |= -1L << (shift + 7);
            }
            require(value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE);
            if (shift != 0) {
                // 能用前面各组表示的值不应再有一组零或符号位.
                long limit = 1L << (signed ? shift - 1 : shift);
                require(value < -limit || value >= limit);
            }
            return (int) value;
        }
        throw new IllegalArgumentException();
    }

    // 将异常表格式错误统一交给方法读取入口处理.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}

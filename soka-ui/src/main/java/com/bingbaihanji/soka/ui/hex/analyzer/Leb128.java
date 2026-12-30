package com.bingbaihanji.soka.ui.hex.analyzer;

import java.nio.ByteBuffer;
import java.util.OptionalLong;

/** DEX 的 32 位变长整数, 失败时不移动输入游标 */
public final class Leb128 {
    // 禁止实例化
    private Leb128() {
        throw new AssertionError();
    }

    /** 校验第五字节的高位及终止标志 */
    public static OptionalLong read(ByteBuffer input, boolean signed) {
        long value = 0;
        int pos = input.position();
        for (int shift = 0; shift <= 28 && pos < input.limit(); shift += 7) {
            int b = Byte.toUnsignedInt(input.get(pos++));
            value |= (long) (b & 127) << shift;
            if (b < 128) {
                if (signed && (b & 64) != 0) {
                    value |= -1L << (shift + 7);
                }
                if (signed ? value != (int) value : value > 0xffff_ffffL) {
                    return OptionalLong.empty();
                }
                input.position(pos);
                return OptionalLong.of(value);
            }
        }
        return OptionalLong.empty();
    }
}

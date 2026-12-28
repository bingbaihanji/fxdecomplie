package com.bingbaihanji.bdec.dex;

/**
 * DEX 数组指令. value 为目标或待写入的值槽, array 为数组槽, index 为索引槽.
 * new-array 用 index 保存长度槽且 array 为 -1, array-length 的 index 为 -1.
 */
record DexArrayOp(int op, int value, int array, int index) {
    // 返回指令占用的 16 位单元数, 未支持的操作码返回 0.
    static int width(int op) {
        if (op == 0x21) {
            return 1;
        }
        return op == 0x23 || (op >= 0x44 && op <= 0x51) ? 2 : 0;
    }

    // 按指令格式提取无符号槽号, 类型索引由调用方解析.
    static DexArrayOp read(short[] words, int pc, int registers) {
        if (words == null || pc < 0 || pc >= words.length || registers <= 0 || registers > 0xffff) {
            throw new IllegalArgumentException("数组指令位置或寄存器数量越界");
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 0xff;
        int units = width(op);
        if (units == 0 || units > words.length - pc) {
            throw new IllegalArgumentException("不支持或截断的数组指令: " + op);
        }

        DexArrayOp decoded;
        if (op == 0x21 || op == 0x23) {
            // 12x 和 22c 共用首字的两个四位槽, 22c 的次字不是寄存器.
            int dest = (word >>> 8) & 0xf;
            int source = word >>> 12;
            decoded = op == 0x21 ? new DexArrayOp(op, dest, source, -1) : new DexArrayOp(op, dest, -1, source);
        } else {
            // 23x 的次字从低到高依次为数组槽和索引槽.
            int operands = Short.toUnsignedInt(words[pc + 1]);
            decoded = new DexArrayOp(op, word >>> 8, operands & 0xff, operands >>> 8);
        }
        // 仅 aget-wide 和 aput-wide 的值占两槽, 数组引用和索引始终占一槽.
        int slots = op == 0x45 || op == 0x4c ? 2 : 1;
        if (decoded.value > registers - slots || decoded.array >= registers || decoded.index >= registers) {
            throw new IllegalArgumentException("数组指令寄存器越界: " + pc);
        }
        return decoded;
    }

    // 核对读写指令的分量类型, 多维数组去掉一层后仍是引用.
    String component(String arrayDescriptor) {
        if (!DexTypes.validType(arrayDescriptor) || !arrayDescriptor.startsWith("[")) {
            throw new IllegalArgumentException("非法数组描述符: " + arrayDescriptor);
        }
        char kind = arrayDescriptor.charAt(1);
        boolean matches = switch (op) {
            case 0x21, 0x23 -> true;
            case 0x44, 0x4b -> kind == 'I' || kind == 'F';
            case 0x45, 0x4c -> kind == 'J' || kind == 'D';
            case 0x46, 0x4d -> kind == 'L' || kind == '[';
            case 0x47, 0x4e -> kind == 'Z';
            case 0x48, 0x4f -> kind == 'B';
            case 0x49, 0x50 -> kind == 'C';
            case 0x4a, 0x51 -> kind == 'S';
            default -> false;
        };
        if (!matches) {
            throw new IllegalArgumentException("数组操作码与分量类型不匹配: " + op + ", " + arrayDescriptor);
        }
        return arrayDescriptor.substring(1);
    }

    // 仅 aput 系列指令写入数组元素.
    boolean store() {
        return op >= 0x4b && op <= 0x51;
    }
}

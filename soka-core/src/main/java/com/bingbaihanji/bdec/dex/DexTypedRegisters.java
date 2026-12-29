package com.bingbaihanji.bdec.dex;

/** 直线代码的寄存器文件, 每个定义保留精确的 DEX 类型和对应的源码表达式. */
final class DexTypedRegisters {
    /** 不可变的值允许重叠移动在覆盖旧槽后继续使用原表达式. */
    private record Value(String descriptor, String expression, int width, String generic, boolean sharedNull,
                         Integer compact) {}

    // 返回值与字段读写共用 DEX 宽度分类.
    static int kind(String descriptor) {
        return switch (descriptor.charAt(0)) {
            case 'L', '[' -> 2;
            case 'D', 'J' -> 1;
            default -> 0;
        };
    }

    // 只在起始槽保存定义, 宽值的第二槽和未定义槽都不可单独读取.
    private final Value[] starts;

    // DEX 的 registers_size 是无符号 16 位数.
    DexTypedRegisters(int size) {
        if (size < 0 || size > 0xffff) {
            throw new IllegalArgumentException("寄存器数量越界: " + size);
        }
        starts = new Value[size];
    }

    // 分支使用各自的槽快照, 定义本身不可变.
    DexTypedRegisters copy() {
        var result = new DexTypedRegisters(starts.length);
        System.arraycopy(starts, 0, result.starts, 0, starts.length);
        return result;
    }

    // 仅保留在出口处活跃的完整值. 高半槽自身没有定义, 不对它单独执行覆盖失效.
    void retainLive(java.util.BitSet live) {
        for (int i = 0; i < starts.length; i++) {
            if (!live.get(i)) {
                starts[i] = null;
            }
        }
    }

    // 异常边和正常汇合点只能沿用所有路径均未被覆盖的定义, 包括宽值的高半槽.
    void retain(DexTypedRegisters other) {
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] != other.starts[i]) {
                starts[i] = null;
            }
        }
    }

    // 读取当前版本的声明类型.
    String descriptor(int slot) {
        return valueAt(slot).descriptor();
    }

    // 仅非数组的 long 和 double 占用相邻两槽.
    static int width(String descriptor) {
        if (!DexTypes.validType(descriptor)) {
            throw new IllegalArgumentException("非法寄存器类型: " + descriptor);
        }
        return descriptor.equals("J") || descriptor.equals("D") ? 2 : 1;
    }

    // 校验定义后再写入, 不允许空表达式占用寄存器.
    void put(int slot, String descriptor, String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("寄存器表达式为空");
        }
        put(slot, descriptor, expression, "");
    }

    // 源码泛型只属于当前定义. move 保留证据, 擦除 PHI 和寄存器重用不继承旧实参.
    void put(int slot, String descriptor, String expression, String generic) {
        write(slot, new Value(descriptor, expression, width(descriptor), generic, false, null));
    }

    // 只由 SSA 核准的零定义写入. 普通读取保持 Object 静态类型, 调用实参按目标原型另行定型.
    void putSharedNull(int slot) {
        write(slot, new Value("Ljava/lang/Object;", "((java.lang.Object) null)", 1, "", true, null));
    }

    // 同一零定义可同时表示数字和空引用, 但 move 和 move-object 只保留各自的类别.
    void putSharedInteger(int slot, int bits, boolean nullable) {
        if (bits < -8 || bits > 7 || nullable && bits != 0) {
            throw new IllegalArgumentException("非法共享常量");
        }
        write(slot, new Value("I", Integer.toString(bits), 1, "", nullable, bits));
    }

    // 普通变量不参与使用点常量转换.
    Integer sharedInteger(int slot) {
        return valueAt(slot).compact();
    }

    // 证据属于当前值而非槽或表达式文本, 复制和分支快照沿用原定义.
    boolean isSharedNull(int slot) {
        return valueAt(slot).sharedNull();
    }

    // 读取经过字段或集合调用核准的源码参数.
    String generic(int slot) {
        return valueAt(slot).generic();
    }

    // 描述符必须完全一致, 不进行数值转换或引用类型推断.
    String read(int slot, String descriptor) {
        Value value = valueAt(slot);
        if (!value.descriptor().equals(descriptor) || value.expression().isEmpty()) {
            throw new IllegalArgumentException("寄存器类型不匹配: v" + slot);
        }
        return value.expression();
    }

    // 无法命名的外围匿名实例只能用于沿捕获链取值, 不可作为普通 Java 表达式逸出.
    void putEnclosing(int slot, String descriptor) {
        write(slot, new Value(descriptor, "", 1, "", false, null));
    }

    // 校验实际接收者而非仅按字段名跨层解析.
    boolean enclosing(int slot, String descriptor) {
        Value value = valueAt(slot);
        return value.descriptor().equals(descriptor) && value.expression().isEmpty();
    }

    // 解码 move, move-wide 和 move-object, 返回占用的 16 位指令单元数.
    int move(short[] words, int pc) {
        if (words == null || pc < 0 || pc >= words.length) {
            throw new IllegalArgumentException("移动指令位置越界: " + pc);
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 0xff;
        int units = switch (op) {
            case 1, 4, 7 -> 1;
            case 2, 5, 8 -> 2;
            case 3, 6, 9 -> 3;
            default -> throw new IllegalArgumentException("非法移动操作码: " + op);
        };
        // 32x 的首字高 8 位保留, 必须为零.
        if (units > words.length - pc || (units == 3 && word != op)) {
            throw new IllegalArgumentException("移动指令截断或保留位非零");
        }

        int dest = switch (units) {
            case 1 -> (word >>> 8) & 0xf;
            case 2 -> word >>> 8;
            default -> Short.toUnsignedInt(words[pc + 1]);
        };
        int source = units == 1 ? word >>> 12 : Short.toUnsignedInt(words[pc + units - 1]);
        // 先读取完整定义, 再检查指令类别并写入, 允许源和目标相差一槽.
        Value value = valueAt(source);
        if (value.sharedNull() && value.compact() != null && (op >= 7 || op <= 3)) {
            if (op >= 7) {
                putSharedNull(dest);
            } else {
                putSharedInteger(dest, 0, false);
            }
            return units;
        }
        boolean compatible = switch (value.descriptor().charAt(0)) {
            case 'J', 'D' -> op >= 4 && op <= 6;
            case 'L', '[' -> op >= 7;
            default -> op <= 3;
        };
        if (!compatible) {
            throw new IllegalArgumentException("移动指令与源类型不匹配: v" + source);
        }
        write(dest, value);
        return units;
    }

    // 循环临时写入可能破坏已有宽值, 从循环入口同时移除被覆盖的首槽和尾槽.
    void invalidate(int slot) {
        if (slot > 0 && starts[slot - 1] != null && starts[slot - 1].width() == 2) {
            starts[slot - 1] = null;
        }
        starts[slot] = null;
    }

    // 读取已定义的起始槽, 拒绝从宽值中间取数.
    private Value valueAt(int slot) {
        if (slot < 0 || slot >= starts.length || starts[slot] == null) {
            throw new IllegalArgumentException("寄存器不可读: v" + slot);
        }
        return starts[slot];
    }

    // 写入区间可能同时覆盖左侧宽值的尾槽和右侧值的起始槽.
    private void write(int slot, Value value) {
        if (slot < 0 || slot > starts.length - value.width()) {
            throw new IllegalArgumentException("寄存器写入越界: v" + slot);
        }
        if (slot > 0 && starts[slot - 1] != null && starts[slot - 1].width() == 2) {
            starts[slot - 1] = null;
        }
        if (value.width() == 2) {
            starts[slot + 1] = null;
        }
        starts[slot] = value;
    }
}

package com.bingbaihanji.bdec.dex;

/** DEX 指令自身的求值效果, 不推断被调用方法内部的行为. */
enum DexEffects {
    // 无异常的寄存器计算和空操作.
    PURE,
    // 跳转和返回决定后继, 不能按无用值删除.
    CONTROL,
    // 接收前一条指令的结果或处理器入口的异常.
    RESULT,
    // 解析常量, 类型检查, 整数除余和显式抛出.
    THROWING,
    // 读取数组长度或元素.
    ARRAY_READ,
    // 写入数组元素或批量填充.
    ARRAY_WRITE,
    // 实例字段读写.
    INSTANCE_READ, INSTANCE_WRITE,
    // 静态字段读写.
    STATIC_READ, STATIC_WRITE,
    // 已声明或无法排除 volatile 的实例字段读写.
    VOLATILE_INSTANCE_READ, VOLATILE_INSTANCE_WRITE,
    // 已声明或无法排除 volatile 的静态字段读写.
    VOLATILE_STATIC_READ, VOLATILE_STATIC_WRITE,
    // 分配实例可能先触发类初始化.
    NEW_INSTANCE,
    // 分配数组不初始化元素类.
    NEW_ARRAY,
    // 普通调用和静态调用.
    INVOKE, INVOKE_STATIC,
    // 显式进入或退出监视器.
    MONITOR,
    // 未识别指令保留异常边, 不允许删除.
    UNKNOWN;

    // 没有字段声明时不能排除 volatile 访问.
    static DexEffects of(int opcode) {
        return of(opcode, null);
    }

    // 操作码决定访问方向和静态性, 仅字段读写需要查询声明.
    static DexEffects of(int opcode, DexCode.Field field) {
        if (opcode >= 0x52 && opcode <= 0x6d) {
            boolean ordered = field == null || field.isVolatile();
            if (opcode <= 0x58) {
                return ordered ? VOLATILE_INSTANCE_READ : INSTANCE_READ;
            }
            if (opcode <= 0x5f) {
                return ordered ? VOLATILE_INSTANCE_WRITE : INSTANCE_WRITE;
            }
            if (opcode <= 0x66) {
                return ordered ? VOLATILE_STATIC_READ : STATIC_READ;
            }
            return ordered ? VOLATILE_STATIC_WRITE : STATIC_WRITE;
        }
        return switch (opcode) {
            case 0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09,
                    0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19,
                    0x2d, 0x2e, 0x2f, 0x30, 0x31 -> PURE;
            case 0x0a, 0x0b, 0x0c, 0x0d -> RESULT;
            case 0x0e, 0x0f, 0x10, 0x11, 0x28, 0x29, 0x2a, 0x2b, 0x2c,
                    0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x3b, 0x3c, 0x3d -> CONTROL;
            case 0x1a, 0x1b, 0x1c, 0x1f, 0x20, 0x27, 0xfe, 0xff -> THROWING;
            case 0x1d, 0x1e -> MONITOR;
            case 0x21, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49, 0x4a -> ARRAY_READ;
            case 0x22 -> NEW_INSTANCE;
            case 0x23, 0x24, 0x25 -> NEW_ARRAY;
            case 0x26, 0x4b, 0x4c, 0x4d, 0x4e, 0x4f, 0x50, 0x51 -> ARRAY_WRITE;
            case 0x6e, 0x6f, 0x70, 0x72, 0x74, 0x75, 0x76, 0x78, 0xfa, 0xfb, 0xfc, 0xfd -> INVOKE;
            case 0x71, 0x77 -> INVOKE_STATIC;
            // 先排除 int 和 long 除余, 剩余数值指令含浮点除余均不抛异常.
            case 0x93, 0x94, 0x9e, 0x9f, 0xb3, 0xb4, 0xbe, 0xbf, 0xd3, 0xd4, 0xdb, 0xdc -> THROWING;
            default -> opcode >= 0x7b && opcode <= 0xe2 ? PURE : UNKNOWN;
        };
    }

    // monitor-exit 的异常按推进后的地址分派, 其他异常仍属于当前指令.
    static int throwAddress(int opcode, int pc, int width) {
        return opcode == 0x1e ? pc + width : pc;
    }

    // 只有明确不会抛异常的指令才能省略异常边.
    boolean canThrow() {
        return this != PURE && this != CONTROL && this != RESULT;
    }

    // 结果无人使用时仅允许删除纯计算.
    boolean discardable() {
        return this == PURE;
    }

    // 是否需要保留 volatile 访问顺序.
    boolean volatileAccess() {
        return this == VOLATILE_INSTANCE_READ || this == VOLATILE_INSTANCE_WRITE
                || this == VOLATILE_STATIC_READ || this == VOLATILE_STATIC_WRITE;
    }

    // 主动使用类可能先执行其静态初始化器.
    boolean initializesClass() {
        return this == NEW_INSTANCE || this == INVOKE_STATIC || this == STATIC_READ || this == STATIC_WRITE
                || this == VOLATILE_STATIC_READ || this == VOLATILE_STATIC_WRITE;
    }

    // 是否读取实例或静态字段.
    boolean fieldRead() {
        return this == INSTANCE_READ || this == STATIC_READ || this == VOLATILE_INSTANCE_READ
                || this == VOLATILE_STATIC_READ;
    }

    // 是否写入实例或静态字段.
    boolean fieldWrite() {
        return this == INSTANCE_WRITE || this == STATIC_WRITE || this == VOLATILE_INSTANCE_WRITE
                || this == VOLATILE_STATIC_WRITE;
    }

    // 是否发起方法调用.
    boolean invocation() {
        return this == INVOKE || this == INVOKE_STATIC;
    }

    // 是否显式分配对象或数组.
    boolean allocation() {
        return this == NEW_INSTANCE || this == NEW_ARRAY;
    }

    // 是否显式操作监视器.
    boolean synchronization() {
        return this == MONITOR;
    }
}

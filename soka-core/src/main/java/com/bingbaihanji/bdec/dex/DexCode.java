package com.bingbaihanji.bdec.dex;

import java.util.Map;

/** 保存方法的寄存器信息, 原始代码单元和按 field_id 索引的本类实例字段. */
record DexCode(int accessFlags, int registers, int inputs, short[] units, Map<Integer, Field> fields) {
    /** 仅保留字段名和类型描述符, 不引用 DEX 缓冲区. */
    record Field(String name, String descriptor) {}

    // 未提供声明信息时不解析任何字段引用.
    DexCode(int accessFlags, int registers, int inputs, short[] units) {
        this(accessFlags, registers, inputs, units, Map.of());
    }

    // 隔离调用方持有的原始数组和字段表.
    DexCode {
        units = units.clone();
        fields = Map.copyOf(fields);
    }

    /** 返回副本, 避免调用方修改已读取的代码. */
    @Override
    public short[] units() {
        return units.clone();
    }
}

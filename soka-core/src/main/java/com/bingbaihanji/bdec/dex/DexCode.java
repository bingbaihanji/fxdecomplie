package com.bingbaihanji.bdec.dex;

import java.util.Map;

/** 只保存当前方法的代码单元和成员元数据, 不持有 DEX 缓冲区. */
record DexCode(int accessFlags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
               Map<Integer, Method> methods, int outputs) {
    /** 本类实例字段或静态数组字段及其写入限制. */
    record Field(String name, String descriptor, boolean isFinal, boolean isStatic) {
        // 旧调用方只提供实例字段.
        Field(String name, String descriptor, boolean isFinal) {
            this(name, descriptor, isFinal, false);
        }

        // 兼容未指定 final 的字段.
        Field(String name, String descriptor) {
            this(name, descriptor, false);
        }
    }

    /** owner 使用内部名, 外部方法未解析声明时 accessFlags 为 -1. */
    record Method(String owner, String name, String descriptor, int accessFlags) {}

    // 未提供声明信息时不解析任何字段引用.
    DexCode(int accessFlags, int registers, int inputs, short[] units) {
        this(accessFlags, registers, inputs, units, Map.of());
    }

    // 未提供方法引用时不假定任何出参空间.
    DexCode(int accessFlags, int registers, int inputs, short[] units, Map<Integer, Field> fields) {
        this(accessFlags, registers, inputs, units, fields, Map.of(), 0);
    }

    // 隔离调用方持有的原始数组和成员表.
    DexCode {
        units = units.clone();
        fields = Map.copyOf(fields);
        methods = Map.copyOf(methods);
    }

    /** 返回副本, 避免调用方修改已读取的代码. */
    @Override
    public short[] units() {
        return units.clone();
    }
}

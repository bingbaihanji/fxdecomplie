package com.bingbaihanji.bdec.dex;

import java.util.List;
import java.util.Map;

/**
 * 只保存当前方法的代码单元和成员元数据, 不持有 DEX 缓冲区.
 * @param parameterNames 按原型顺序排列的不可变参数名, 调试信息缺失或无效时为空列表.
 */
record DexCode(int accessFlags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
               Map<Integer, Method> methods, int outputs, List<Handler> handlers, Map<Integer, String> types,
               List<String> parameterNames, Map<Integer, String> strings, Map<Integer, FieldRef> fieldRefs,
               List<String> exceptions, String signature) {
    // 未携带 Signature 注解的受控输入沿用擦除原型.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs, List<Handler> handlers, Map<Integer, String> types,
            List<String> parameterNames, Map<Integer, String> strings, Map<Integer, FieldRef> fieldRefs,
            List<String> exceptions) {
        this(flags, registers, inputs, units, fields, methods, outputs, handlers, types, parameterNames, strings,
                fieldRefs, exceptions, "");
    }

    /** 字段引用尚未通过声明和继承检查, 不与已核准的本类字段混用. */
    record FieldRef(String owner, String name, String descriptor) {}

    // 未提供外部字段时不解析跨类读写.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs, List<Handler> handlers, Map<Integer, String> types,
            List<String> parameterNames, Map<Integer, String> strings) {
        this(flags, registers, inputs, units, fields, methods, outputs, handlers, types, parameterNames, strings,
                Map.of(), List.of());
    }

    // 保留没有字符串表的调用入口.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs, List<Handler> handlers, Map<Integer, String> types,
            List<String> parameterNames) {
        this(flags, registers, inputs, units, fields, methods, outputs, handlers, types, parameterNames, Map.of());
    }

    /** code-unit 半开区间. type 为内部名, null 表示最后的 catch-all. */
    record Handler(int start, int end, int target, String type) {}

    // 兼容未提供调试参数名的完整构造方法.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs, List<Handler> handlers, Map<Integer, String> types) {
        this(flags, registers, inputs, units, fields, methods, outputs, handlers, types, List.of());
    }

    // 未提供分配类型时禁止猜测 new-instance 的类.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs, List<Handler> handlers) {
        this(flags, registers, inputs, units, fields, methods, outputs, handlers, Map.of());
    }

    // 普通控制流没有保护区间.
    DexCode(int flags, int registers, int inputs, short[] units, Map<Integer, Field> fields,
            Map<Integer, Method> methods, int outputs) {
        this(flags, registers, inputs, units, fields, methods, outputs, List.of());
    }

    /** 本类字段及其写入限制. encoded 表示存在不能视为默认值的编码初值. */
    record Field(String name, String descriptor, boolean isFinal, boolean isStatic, boolean encoded,
                 String sourceType, boolean isVolatile) {
        // 手工输入未指定 volatile 标志时按普通已声明字段处理.
        Field(String name, String descriptor, boolean isFinal, boolean isStatic, boolean encoded, String sourceType) {
            this(name, descriptor, isFinal, isStatic, encoded, sourceType, false);
        }

        // 没有可验证的字段泛型签名时沿用擦除声明.
        Field(String name, String descriptor, boolean isFinal, boolean isStatic, boolean encoded) {
            this(name, descriptor, isFinal, isStatic, encoded, "");
        }

        // 没有编码初值的声明.
        Field(String name, String descriptor, boolean isFinal, boolean isStatic) {
            this(name, descriptor, isFinal, isStatic, false);
        }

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
        handlers = List.copyOf(handlers);
        types = Map.copyOf(types);
        parameterNames = List.copyOf(parameterNames);
        exceptions = List.copyOf(exceptions);
        strings = Map.copyOf(strings);
        fieldRefs = Map.copyOf(fieldRefs);
    }

    /** 返回副本, 避免调用方修改已读取的代码. */
    @Override
    public short[] units() {
        return units.clone();
    }
}

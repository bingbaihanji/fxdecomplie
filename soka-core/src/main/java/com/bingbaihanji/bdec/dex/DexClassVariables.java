package com.bingbaihanji.bdec.dex;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 类形参的源码声明和最左上界, 保留声明顺序供接收者实参绑定. */
record DexClassVariables(String prefix, Map<String, String> bounds) {
    // 静态成员和没有 Signature 的类都不引入类变量.
    static final DexClassVariables EMPTY = new DexClassVariables("", Map.of());

    // 解析器的可变表不跨成员共享, Map.copyOf 不能保证迭代顺序.
    DexClassVariables {
        bounds = Collections.unmodifiableMap(new LinkedHashMap<>(bounds));
    }

    /** 只解析无父边的类声明, 空串代表没有类签名. */
    static DexClassVariables parse(String signature) {
        return DexGenericSignature.classScope(signature);
    }

    /** 仅用于已核准的无界父边或旧的纯名称入口. */
    static DexClassVariables unbounded(List<String> names) {
        return DexGenericSignature.unbounded(names);
    }

    /** 只返回变量名, 不把 extends 子句带入引用位置. */
    List<String> names() {
        return List.copyOf(bounds.keySet());
    }
}

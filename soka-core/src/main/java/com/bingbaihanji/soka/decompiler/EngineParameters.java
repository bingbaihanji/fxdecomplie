package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;

import java.util.List;

/**
 * 按反编译引擎类型查询参数定义: 内置 bdec + 插件扩展提供的参数.
 */
public final class EngineParameters {

    private EngineParameters() {
        throw new AssertionError("工具类不允许实例化");
    }

    /**
     * 返回指定引擎的参数定义列表
     *
     * @param type 反编译引擎类型
     * @return 参数定义列表,未知或未加载插件返回空列表(不会为 null)
     */
    public static List<DecompilerParameter> forType(DecompilerTypeEnum type) {
        if (DecompilerTypeEnum.BDEC.equals(type)) {
            return BdecParameters.PARAMETERS;
        }
        return DecompilerFactory.extensionFor(type)
                .map(DecompilerExtension::parameters)
                .orElse(List.of());
    }
}

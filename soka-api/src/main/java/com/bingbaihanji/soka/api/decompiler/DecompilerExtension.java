package com.bingbaihanji.soka.api.decompiler;

import com.bingbaihanji.sunsen.api.annotation.ExtensionPoint;

import java.util.List;

/**
 * 反编译引擎插件扩展点.
 * <p>每个反编译引擎插件实现本接口并标注 {@code @Extension}，宿主据此发现可用引擎、
 * 创建引擎实例并读取引擎参数定义。</p>
 */
@ExtensionPoint(id = "soka.decompiler", description = "提供 Soka 反编译引擎")
public interface DecompilerExtension {

    /** 引擎类型元数据(由对应的 Decompiler 实现类自行构建) */
    DecompilerTypeEnum type();

    /** 创建新的引擎实例(宿主负责单例缓存与初始化) */
    Decompiler createDecompiler();

    /** 可处理的最高 class 主版本. 旧插件默认不限制. */
    default int maxClassVersion() {
        return Integer.MAX_VALUE;
    }

    /** 引擎可配置参数定义 */
    default List<DecompilerParameter> parameters() {
        return List.of();
    }
}

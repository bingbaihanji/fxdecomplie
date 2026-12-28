package com.bingbaihanji.soka.api.decompiler;

import java.util.Locale;
import java.util.Objects;

/**
 * 反编译引擎类型元数据.
 * <p>{@link #name} 同时作为引擎唯一标识、菜单/界面展示名称与配置持久化名称,
 * 修改实现类中构建的元数据对象即可统一改变界面与配置状态。</p>
 * <p>API 仅内置 {@link #BDEC}; 其他引擎由对应的 {@link Decompiler} 实现类
 * 自行构建本类对象并通过 {@link Decompiler#getType()} 返回,
 * 新增反编译引擎插件时无需修改本类.</p>
 *
 * @author bingbaihanji
 * @param name    引擎名称(唯一标识与界面显示名称)
 * @param version 引擎版本
 */
public record DecompilerTypeEnum(String name, String version) {

    /** 内置 bdec 反编译引擎. 构建标识随同步的引擎提交更新, 隔离旧版本的源码缓存. */
    public static final DecompilerTypeEnum BDEC =
            new DecompilerTypeEnum("bdec", "1.0.0+7be6a6e");

    public DecompilerTypeEnum {
        String normalizedName = Objects.requireNonNull(name, "name").trim();
        if (normalizedName.isEmpty()) {
            throw new IllegalArgumentException("engine name must not be blank");
        }
        name = normalizedName;
        String normalizedVersion = version == null ? "" : version.trim();
        version = normalizedVersion.isEmpty() ? "unknown" : normalizedVersion;
    }

    /** 创建引擎类型元数据. */
    public static DecompilerTypeEnum of(String name, String version) {
        return new DecompilerTypeEnum(name, version);
    }

    /** 判断候选文本是否匹配引擎名称(忽略大小写与首尾空白). */
    public boolean matchesName(String candidate) {
        return candidate != null && name.equalsIgnoreCase(candidate.trim());
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        return obj instanceof DecompilerTypeEnum other && name.equalsIgnoreCase(other.name);
    }

    @Override
    public int hashCode() {
        return name.toLowerCase(Locale.ROOT).hashCode();
    }

    @Override
    public String toString() {
        return name;
    }
}

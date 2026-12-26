package com.bingbaihanji.soka.model.android;

import java.util.Objects;

/**
 * AndroidManifest 中的一个组件.
 *
 * @author bingbaihanji
 */
public record ApkComponent(ComponentType type, String name, boolean exported, boolean enabled,
                           String declaredName) {

    /** 保留原构造接口和 name 的跳转目标语义. 别名的清单声明名由 declaredName 提供. */
    public ApkComponent(ComponentType type, String name, boolean exported, boolean enabled) {
        this(type, name, exported, enabled, name);
    }

    public ApkComponent {
        Objects.requireNonNull(type, "type");
        name = name == null ? "" : name;
        declaredName = declaredName == null ? name : declaredName;
    }

    public enum ComponentType {
        ACTIVITY,
        ACTIVITY_ALIAS,
        SERVICE,
        RECEIVER,
        PROVIDER
    }
}

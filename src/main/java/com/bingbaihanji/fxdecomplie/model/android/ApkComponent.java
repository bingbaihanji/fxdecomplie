package com.bingbaihanji.fxdecomplie.model.android;

import java.util.Objects;

/**
 * AndroidManifest 中的一个组件.
 *
 * @author bingbaihanji
 */
public record ApkComponent(ComponentType type, String name, boolean exported, boolean enabled) {

    public ApkComponent {
        Objects.requireNonNull(type, "type");
        name = name == null ? "" : name;
    }

    public enum ComponentType {
        ACTIVITY,
        ACTIVITY_ALIAS,
        SERVICE,
        RECEIVER,
        PROVIDER
    }
}

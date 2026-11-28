package com.bingbaihanji.fxdecomplie.model.android;

import java.util.List;

/**
 * APK 清单与 DEX 的摘要信息.
 *
 * @author bingbaihanji
 */
public record ApkInfo(
        String packageName,
        String versionName,
        long versionCode,
        Integer minSdk,
        Integer targetSdk,
        Integer compileSdk,
        String applicationLabel,
        String applicationClass,
        String mainActivity,
        List<String> permissions,
        List<ApkComponent> components,
        List<DexInfo> dexInfos,
        int classCount,
        List<String> duplicateClasses,
        List<String> warnings) {

    public ApkInfo {
        packageName = packageName == null ? "" : packageName;
        versionName = versionName == null ? "" : versionName;
        applicationLabel = applicationLabel == null ? "" : applicationLabel;
        applicationClass = applicationClass == null ? "" : applicationClass;
        mainActivity = mainActivity == null ? "" : mainActivity;
        permissions = List.copyOf(permissions == null ? List.of() : permissions);
        components = List.copyOf(components == null ? List.of() : components);
        dexInfos = List.copyOf(dexInfos == null ? List.of() : dexInfos);
        duplicateClasses = List.copyOf(
                duplicateClasses == null ? List.of() : duplicateClasses);
        warnings = List.copyOf(warnings == null ? List.of() : warnings);
    }
}

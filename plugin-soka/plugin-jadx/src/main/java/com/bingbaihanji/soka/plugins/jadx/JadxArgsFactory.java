package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.constants.AppPaths;
import jadx.api.JadxArgs;
import jadx.api.args.GeneratedRenamesMappingFileMode;

import java.io.File;
import java.util.Map;

/**
 * 创建项目默认的 jadx 参数并应用用户配置
 */
public final class JadxArgsFactory {

    private JadxArgsFactory() {
        throw new AssertionError("utility class");
    }

    /** 从 JadxEngineOptions 创建 JadxArgs */
    public static JadxArgs create(JadxEngineOptions options) {
        JadxArgs args = new JadxArgs();
        args.setSkipResources(true);
        args.setRootDir(AppPaths.jadxRuntimeDir().toFile());
        args.setGeneratedRenamesMappingFileMode(GeneratedRenamesMappingFileMode.IGNORE);
        // 自定义代码加载器没有 inputFiles; 显式指定映射文件路径, 避开上游 DeobfPresets 对 inputFiles[0] 的假设
        args.setGeneratedRenamesMappingFile(
                new File(AppPaths.jadxRuntimeDir().toFile(), "soka-deobf.jobf"));
        JadxOptionsBridge.apply(args, options);
        args.setRenameCondition(new JadxProjectRenameCondition(args.getRenameCondition()));
        return args;
    }

    /** 从 Map 创建 JadxArgs(兼容旧调用方) */
    public static JadxArgs create(Map<String, String> engineOptions) {
        return create(JadxOptionSchema.fromOptionsMap(engineOptions));
    }
}

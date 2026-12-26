package com.bingbaihanji.soka.plugins.jadx;

import jadx.api.JavaClass;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 从 jadx 输出类集合中选择本次请求对应的目标类 
 */
public final class JadxOutputSelector {

    private JadxOutputSelector() {
        throw new AssertionError("utility class");
    }

    @Nullable
    public static JavaClass select(List<JavaClass> classes, String targetType) {
        if (classes == null || classes.isEmpty()) {
            return null;
        }
        String normalizedTarget = ClassNameUtil.normalizeInternalName(targetType);
        for (JavaClass cls : classes) {
            if (matchesTarget(cls, normalizedTarget)) {
                return cls;
            }
        }

        return null;
    }

    private static boolean matchesTarget(JavaClass cls, String normalizedTarget) {
        // 仅以原始二进制名绑定, 防止同名依赖或自动重命名后的别名抢占目标.
        return normalizedTarget.equals(ClassNameUtil.normalizeInternalName(cls.getRawName()))
                || normalizedTarget.equals(ClassNameUtil.normalizeInternalName(
                        cls.getClassNode().getClassInfo().makeRawFullName()));
    }
}
